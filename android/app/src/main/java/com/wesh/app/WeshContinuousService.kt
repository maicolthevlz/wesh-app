package com.wesh.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.IpPrefix
import android.net.wifi.WifiManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import com.wesh.app.nexus.AlwaysOnConsent
import com.wesh.app.nexus.AlwaysOnPlanner
import java.net.Inet4Address
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet

internal object WeshContinuous {
    private val states = CopyOnWriteArraySet<(WeshSessionState) -> Unit>()
    private val messages = CopyOnWriteArraySet<(String) -> Unit>()
    @Volatile var enabled = false
        private set
    @Volatile var state = WeshSessionState("idle", "", null)
        private set

    fun publish(value: WeshSessionState, running: Boolean = true) {
        enabled = running
        state = value
        states.forEach { it(value) }
    }

    fun changed(peer: String) = messages.forEach { it(peer) }

    fun addListeners(state: (WeshSessionState) -> Unit, message: (String) -> Unit) {
        states.add(state)
        messages.add(message)
    }

    fun removeListeners(state: (WeshSessionState) -> Unit, message: (String) -> Unit) {
        states.remove(state)
        messages.remove(message)
    }
}

class WeshContinuousService : Service() {
    companion object {
        private const val PAUSE = "com.wesh.app.PAUSE_CONTINUOUS"
        private const val ALWAYS_ON = "com.wesh.app.ALWAYS_ON"
        private const val PEER = "peer"
        private const val ALWAYS_ON_ENABLED = "always_on_enabled"
        private const val ALWAYS_ON_EXCLUDED = "always_on_excluded"
        private const val CHANNEL = "wesh_network"
        private const val NOTIFICATION_ID = 42627
        @Volatile private var active: WeshContinuousService? = null

        fun start(context: Context, pin: String) {
            val intent = Intent(context, WeshContinuousService::class.java).putExtra(PEER, pin)
            context.startForegroundService(intent)
        }

        private fun preferences(context: Context) = context.getSharedPreferences("wesh_continuous", Context.MODE_PRIVATE)

        fun rememberedPeer(context: Context): String? = preferences(context).getString(PEER, null)

        private fun forget(context: Context) { preferences(context).edit().remove(PEER).commit() }

        fun pause(context: Context) {
            forget(context)
            context.stopService(Intent(context, WeshContinuousService::class.java))
        }

        /**
         * Always On 2.0 consent. One choice covers every trusted contact; the person can leave out
         * single contacts, pause everything from Tú or the notification, and turn it back on.
         */
        data class AlwaysOnSettings(val enabled: Boolean, val decided: Boolean, val excluded: Set<String>)

        fun alwaysOnSettings(context: Context): AlwaysOnSettings = preferences(context).let {
            AlwaysOnSettings(it.getBoolean(ALWAYS_ON_ENABLED, false), it.contains(ALWAYS_ON_ENABLED),
                it.getStringSet(ALWAYS_ON_EXCLUDED, emptySet())!!.toSet())
        }

        /** Contacts Always On keeps reachable right now: every trusted contact not left out. */
        fun alwaysOnContacts(context: Context): Set<String> {
            val settings = alwaysOnSettings(context)
            val trusted = ChatStore(context.applicationContext).use { store ->
                store.contacts().filterNot { it.blocked }.map { it.fingerprint }
            }
            return AlwaysOnConsent.reachable(settings.enabled, trusted, settings.excluded)
        }

        /** The initial consent, or the global switch in Tú. Starts or stops the service. */
        fun setAlwaysOnEnabled(context: Context, enabled: Boolean) {
            preferences(context).edit().putBoolean(ALWAYS_ON_ENABLED, enabled).remove(PEER).commit()
            WeshPulse.refresh(context)
            if (enabled) startAlwaysOn(context)
            else context.stopService(Intent(context, WeshContinuousService::class.java))
        }

        /** Leaves one contact out of Always On, or brings it back. */
        fun setAlwaysOn(context: Context, fingerprint: String, included: Boolean) {
            val excluded = alwaysOnSettings(context).excluded.toMutableSet()
                .apply { if (included) remove(fingerprint) else add(fingerprint) }
            preferences(context).edit().putStringSet(ALWAYS_ON_EXCLUDED, excluded).commit()
            startAlwaysOn(context)
        }

        /**
         * Starts Always On when consent is on and someone is reachable. Called when the app opens
         * and when a new contact is added; never on boot, never after the person paused it.
         */
        fun startAlwaysOn(context: Context) {
            if (alwaysOnContacts(context).isEmpty()) {
                if (active?.alwaysOn == true) context.stopService(Intent(context, WeshContinuousService::class.java))
                return
            }
            if (active?.alwaysOn == true) return
            context.startForegroundService(Intent(context, WeshContinuousService::class.java).setAction(ALWAYS_ON))
        }

        /** Pauses Always On for everyone: the same as Pausar in the notification. */
        fun pauseAlwaysOn(context: Context) = setAlwaysOnEnabled(context, false)

        val alwaysOnRunning: Boolean get() = active?.alwaysOn == true

        fun flush() { active?.engine?.flush() }
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var engine: WeshSessionEngine
    private lateinit var networkManager: ConnectivityManager
    private lateinit var nsd: NsdManager
    private var peer = ""
    private var alwaysOn = false
    private val planner = AlwaysOnPlanner(System::currentTimeMillis)
    private var store: ChatStore? = null
    private var sessionPeer: String? = null
    private var sessionSince = 0L
    private var attempt: String? = null
    private var knownContacts: Set<String> = emptySet()
    private val failure: (String) -> Unit = { main.post { attempt?.let(planner::failed); attempt = null } }
    private var self = ""
    private var generation = 0
    private var route: Route? = null
    private var online = false
    private var registration: NsdManager.RegistrationListener? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private var multicast: WifiManager.MulticastLock? = null
    private var discoveryStarted = 0L
    private var resumeDiscoveryAt = 0L
    private var routeStarted = 0L
    private var directCooldown = 0L
    private var advertisedEpoch = Long.MIN_VALUE
    private var resolving = false
    private var resolvedAt = 0L
    private val candidates = linkedMapOf<String, NsdServiceInfo>()

    private data class Route(val network: Network?, val host: String, val direct: WifiDirectLink.Link?, val subnet: IpPrefix? = null)
    private val tick = object : Runnable {
        override fun run() {
            if (!online) return
            if (alwaysOn) {
                runCatching { plan() }
                main.postDelayed(this, WeshPower.plan(this@WeshContinuousService).tickMs)
                return
            }
            try { reconcile() } catch (_: Exception) {
                clearTransport()
                route = null
                WeshContinuous.publish(WeshSessionState("limited", "", peer))
            }
            val saving = getSystemService(PowerManager::class.java).isPowerSaveMode
            main.postDelayed(this, if (saving) 15000 else 5000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        networkManager = getSystemService(ConnectivityManager::class.java)
        nsd = getSystemService(NsdManager::class.java)
        engine = WeshSessionEngine(applicationContext, { state ->
            if (alwaysOn) WeshNexus.sessionChanged(state)
            main.post {
                if (online && alwaysOn) {
                    track(state)
                    WeshContinuous.publish(state)
                } else if (online && state.peer == peer) {
                    WeshContinuous.publish(state)
                }
            }
        }, WeshContinuous::changed)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == PAUSE) {
            forget(this)
            // Pausar is the person's explicit decision to stop WESH: it turns Always On off.
            preferences(this).edit().putBoolean(ALWAYS_ON_ENABLED, false).commit()
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ALWAYS_ON) {
            beginAlwaysOn()
            return START_NOT_STICKY
        }
        if (alwaysOn) endAlwaysOn()
        val pin = intent?.getStringExtra(PEER)
        if (pin == null || !Regex("[0-9a-f]{64}").matches(pin)) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            startForeground(NOTIFICATION_ID, notice())
            val local = engine.localIdentity().first
            if (online && peer == pin) return START_NOT_STICKY
            preferences(this).edit().putString(PEER, pin).apply()
            main.removeCallbacks(tick)
            clearTransport()
            route = null
            directCooldown = 0L
            peer = pin
            self = local
            online = true
            active = this
            WeshContinuous.publish(WeshSessionState("searching", "", peer))
            main.post(tick)
        } catch (_: Exception) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun notice(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Conectividad WESH", NotificationManager.IMPORTANCE_LOW))
        val launch = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val pause = PendingIntent.getService(this, 1, Intent(this, WeshContinuousService::class.java).setAction(PAUSE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("WESH activo")
            .setContentText(if (alwaysOn) "Disponible para tus contactos elegidos" else "Disponible para el contacto que elegiste")
            .setContentIntent(launch)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Pausar", pause).build())
            .build()
    }

    private fun beginAlwaysOn() {
        try {
            if (alwaysOnContacts(this).isEmpty()) { stopSelf(); return }
            if (alwaysOn && online) return
            main.removeCallbacks(tick)
            clearTransport()
            route = null
            alwaysOn = true
            startForeground(NOTIFICATION_ID, notice())
            store = store ?: ChatStore(applicationContext)
            peer = ""
            online = true
            active = this
            WeshPulse.refresh(applicationContext)
            WeshNexus.serviceEngine = engine
            WeshNexus.addFailureListener(failure)
            WeshNexus.start(applicationContext, false, WeshNexus.OWNER_SERVICE)
            WeshNexusLan.acquire(applicationContext, WeshNexus.OWNER_SERVICE)
            WeshNexusBle.acquire(applicationContext, WeshNexus.OWNER_SERVICE)
            WeshContinuous.publish(WeshSessionState("listening", "", null))
            main.post(tick)
        } catch (_: Exception) {
            endAlwaysOn()
            stopSelf()
        }
    }

    private fun endAlwaysOn() {
        if (!alwaysOn) return
        alwaysOn = false
        main.removeCallbacks(tick)
        WeshNexus.removeFailureListener(failure)
        WeshNexusLan.release(WeshNexus.OWNER_SERVICE)
        WeshNexusBle.release(WeshNexus.OWNER_SERVICE)
        WeshNexusBle.urgent = false
        WeshNexus.stop(WeshNexus.OWNER_SERVICE)
        if (WeshNexus.serviceEngine === engine) WeshNexus.serviceEngine = null
        engine.stop()
        sessionPeer = null
        attempt = null
        knownContacts = emptySet()
    }

    private fun track(state: WeshSessionState) {
        if (state.status == "authenticated") {
            if (sessionPeer != state.peer) {
                sessionPeer = state.peer
                sessionSince = System.currentTimeMillis()
            }
            attempt = null
        } else if (state.status != "pairing") {
            sessionPeer = null
        }
    }

    /** One Always On step: refresh who is nearby and let the planner pick the next contact. */
    private fun plan() {
        val chats = store ?: return
        val settings = alwaysOnSettings(this)
        val contacts = chats.contacts().filterNot { it.blocked }.map { it.fingerprint }.toSet()
        val allowed = AlwaysOnConsent.reachable(settings.enabled, contacts, settings.excluded)
        if (allowed.isEmpty()) { stopSelf(); return }
        planner.retain(allowed)
        // New contacts and presence keys arrive with sessions; reload them only when they change.
        if (contacts != knownContacts) {
            knownContacts = contacts
            WeshNexus.refreshContacts(applicationContext)
        }
        // A contact already in a session on the app's own engine is left alone until that ends.
        val held = WeshNexus.appEngine?.state()?.takeIf { it.status != "idle" }?.peer
        val nearby = WeshNexus.nearbyContacts().filterKeys { it != held }
        val state = engine.state()
        val current = state.peer?.takeIf { state.status == "authenticated" }
        // A contact that reached us is kept for its turn even if it is not on our own list.
        val pool = if (current != null && current in contacts) allowed + current else allowed
        val candidates = pool.map { AlwaysOnPlanner.Candidate(it, nearby.containsKey(it), chats.pending(it).size) }
        // Scan Bluetooth more often while someone has messages waiting for them.
        WeshNexusBle.urgent = candidates.any { it.pending > 0 }
        if (current != null && candidates.firstOrNull { it.fingerprint == current }?.pending == 0) planner.synced(current)
        val busy = WeshNexus.connecting || state.status == "connecting" || state.status == "pairing"
        // WESH Power Engine: the person's preference, the battery, heat and the system saver.
        val saving = WeshPower.plan(this).saver
        when (val decision = planner.decide(candidates, current, sessionSince, busy, saving)) {
            AlwaysOnPlanner.Decision.Stay -> Unit
            AlwaysOnPlanner.Decision.Release -> engine.stop()
            is AlwaysOnPlanner.Decision.Connect -> reach(decision.fingerprint, nearby)
            is AlwaysOnPlanner.Decision.Rotate -> {
                engine.stop()
                reach(decision.to, nearby)
            }
        }
    }

    private fun reach(fingerprint: String, nearby: Map<String, com.wesh.app.nexus.DeviceRegistry.Person>) {
        val person = nearby[fingerprint] ?: return
        attempt = fingerprint
        runCatching { WeshNexus.connect(person.key) }.onFailure {
            planner.failed(fingerprint)
            attempt = null
        }
    }

    private fun reconcile() {
        val direct = WifiDirectLink.state
        val lan = wifiRoute()
        val now = SystemClock.elapsedRealtime()
        val authenticated = engine.state().status == "authenticated"
        val kind = route?.let { if (it.direct == null) WeshRouteKind.LAN else WeshRouteKind.DIRECT }
        if (!authenticated && kind == WeshRouteKind.DIRECT && now - routeStarted >= 45000 && lan != null) {
            directCooldown = now + 120000
        }
        val next = when (WeshNexusPolicy.choose(direct != null, lan != null, kind, authenticated, now < directCooldown)) {
            WeshRouteKind.DIRECT -> direct?.let { Route(null, it.host, it) }
            WeshRouteKind.LAN -> lan
            null -> null
        }
        if (next != route) {
            clearTransport()
            route = next
            routeStarted = now
            WeshContinuous.publish(WeshSessionState(if (next == null) "limited" else "searching", "", peer))
        }
        val current = next ?: return
        if (current.direct != null) {
            engine.start(peer, current.host, current.direct.groupOwner, true)
            return
        }
        val epoch = System.currentTimeMillis() / WeshRendezvous.EPOCH_MS
        if (WeshRendezvous.host(self, peer)) {
            engine.start(peer, current.host, true, false)
            if (epoch != advertisedEpoch || registration == null) advertise(epoch, current.network)
        } else {
            if (authenticated) {
                if (discovery != null) stopDiscovery()
            } else {
                val saving = WeshPower.plan(this).saver
                val window = if (saving) 15000L else 25000L
                if (discovery != null && now - discoveryStarted >= window) {
                    stopDiscovery()
                    resumeDiscoveryAt = now + if (saving) 45000L else 15000L
                }
                if (discovery == null && now >= resumeDiscoveryAt) discover()
                if (discovery != null) resolveNext()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun wifiRoute(): Route? = networkManager.allNetworks.firstNotNullOfOrNull { network ->
        val caps = networkManager.getNetworkCapabilities(network) ?: return@firstNotNullOfOrNull null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@firstNotNullOfOrNull null
        val address = networkManager.getLinkProperties(network)?.linkAddresses?.firstOrNull {
            it.address is Inet4Address && (it.address.isSiteLocalAddress || it.address.isLinkLocalAddress)
        }
        address?.address?.hostAddress?.let { Route(network, it, null, IpPrefix(address.address, address.prefixLength)) }
    }

    private fun advertise(epoch: Long, network: Network?) {
        registration?.let { runCatching { nsd.unregisterService(it) } }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) = Unit
            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
                main.post { if (registration === this) registration = null }
            }
        }
        val info = NsdServiceInfo().apply {
            serviceType = WeshRendezvous.TYPE
            serviceName = "Wesh-" + UUID.randomUUID().toString().take(12)
            port = WeshSessionEngine.PORT
            setAttribute("pair", WeshRendezvous.token(self, peer, epoch))
            if (android.os.Build.VERSION.SDK_INT >= 33) setNetwork(network)
        }
        registration = listener
        advertisedEpoch = epoch
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    private fun discover() {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onStartDiscoveryFailed(type: String, code: Int) {
                main.post { if (discovery === this) stopDiscovery() }
            }
            override fun onServiceLost(info: NsdServiceInfo) {
                main.post { if (discovery === this) candidates.remove(info.serviceName) }
            }
            override fun onServiceFound(info: NsdServiceInfo) {
                main.post {
                    if (discovery !== this || candidates.size >= 48 ||
                        !info.serviceName.startsWith("Wesh-")) return@post
                    candidates[info.serviceName] = info
                    resolveNext()
                }
            }
        }
        discovery = listener
        discoveryStarted = SystemClock.elapsedRealtime()
        multicast = applicationContext.getSystemService(WifiManager::class.java)
            .createMulticastLock("wesh-local-discovery").apply { setReferenceCounted(false); acquire() }
        val network = route?.network
        if (android.os.Build.VERSION.SDK_INT >= 33 && network != null) {
            nsd.discoverServices(WeshRendezvous.TYPE, NsdManager.PROTOCOL_DNS_SD, network, main::post, listener)
        } else nsd.discoverServices(WeshRendezvous.TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    @Suppress("DEPRECATION")
    private fun resolveNext() {
        if (resolving || android.os.SystemClock.elapsedRealtime() - resolvedAt < 1500) return
        val entry = candidates.entries.firstOrNull() ?: return
        val info = entry.value
        candidates.remove(entry.key)
        val activeGeneration = generation
        resolving = true
        resolvedAt = android.os.SystemClock.elapsedRealtime()
        try {
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(service: NsdServiceInfo, code: Int) {
                    main.post { if (generation == activeGeneration) resolving = false }
                }
                override fun onServiceResolved(service: NsdServiceInfo) {
                    main.post {
                        if (generation != activeGeneration || !online) return@post
                        resolving = false
                        val token = service.attributes["pair"]?.toString(Charsets.US_ASCII)
                        val epoch = System.currentTimeMillis() / WeshRendezvous.EPOCH_MS
                        val current = route ?: return@post
                        val addresses = if (android.os.Build.VERSION.SDK_INT >= 34) service.hostAddresses
                            else listOfNotNull(service.host)
                        val ip = addresses.filterIsInstance<Inet4Address>()
                            .firstOrNull { current.subnet?.contains(it) == true } ?: return@post
                        if (service.port != WeshSessionEngine.PORT ||
                            !WeshRendezvous.matches(token, self, peer, epoch)) return@post
                        runCatching { engine.start(peer, ip.hostAddress ?: return@post, false, false, current.network) }
                    }
                }
            })
        } catch (_: RuntimeException) {
            resolving = false
        }
    }

    private fun stopDiscovery() {
        generation++
        resolving = false
        candidates.clear()
        discovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        discovery = null
        multicast?.let { if (it.isHeld) it.release() }
        multicast = null
    }

    private fun clearTransport() {
        stopDiscovery()
        resumeDiscoveryAt = 0L
        registration?.let { runCatching { nsd.unregisterService(it) } }
        registration = null
        advertisedEpoch = Long.MIN_VALUE
        engine.stop()
    }

    override fun onDestroy() {
        endAlwaysOn()
        store?.close()
        store = null
        online = false
        if (active === this) active = null
        main.removeCallbacks(tick)
        clearTransport()
        engine.close()
        WeshContinuous.publish(WeshSessionState("idle", "", null), running = false)
        WeshPulse.refresh(applicationContext)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
