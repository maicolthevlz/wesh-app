package com.wesh.app

import android.content.Context
import android.net.Network
import com.wesh.app.nexus.DeviceRegistry
import com.wesh.app.nexus.LinkPlanner
import com.wesh.app.nexus.NexusAvailability
import com.wesh.app.nexus.NexusSighting
import com.wesh.app.nexus.NexusTransport
import com.wesh.app.nexus.PresenceBeacon
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Nexus 2.0 runtime (WESH NEXT Block A), shared with the Always On service (Block B).
 *
 * Adapters report sightings here, the unified [DeviceRegistry] turns them into people, and
 * [connect] lets the [LinkPlanner] pick the transport, so nobody chooses Bluetooth, Wi-Fi or an
 * address by hand. Connecting is never trusting: a person who is not a contact yet goes through
 * WESH Pair 1 in the session engine, where both people compare six digits.
 *
 * Adapters wired today: LAN (DNS-SD `_wesh-nexus._tcp.`) and BLE (GATT or L2CAP behind
 * [WeshGattConnection]; the Radar screen's discovery while WESH is open, [WeshNexusBle] for
 * Always On with WESH closed). Every other transport reports its availability honestly, mostly
 * [NexusAvailability.NOT_IMPLEMENTED], until its adapter exists.
 */
internal object WeshNexus {
    const val PORT = 42628

    fun interface BleConnector {
        fun connect(endpoint: String, done: (Result<WeshBleTransport.Link>) -> Unit)
    }

    data class LanRoute(val host: String, val network: Network?)

    private data class Pending(val key: String, val transport: NexusTransport, val endpoint: String, var failures: Int = 0)

    private val clock: () -> Long = System::currentTimeMillis
    val registry = DeviceRegistry(clock)
    val planner = LinkPlanner(clock)

    /** The app's own engine, used while WESH is on screen. */
    @Volatile var appEngine: WeshSessionEngine? = null
    /** The Always On service's engine; takes over while the service holds Nexus (Block B). */
    @Volatile var serviceEngine: WeshSessionEngine? = null
    val engine: WeshSessionEngine? get() = serviceEngine ?: appEngine
    /** The Radar screen's Bluetooth connector; used while WESH is on screen. */
    @Volatile var bleConnector: BleConnector? = null
    /** True while the app's activity is visible. With WESH closed, [WeshNexusBle] opens links. */
    @Volatile var uiForeground = false
    @Volatile var lanRoute: LanRoute? = null
    @Volatile var active = false
        private set
    /** True while the radar is on screen: only then can someone new start an introduction with us. */
    @Volatile var openToIntroductions = false
        private set

    private val availability = java.util.concurrent.ConcurrentHashMap<NexusTransport, NexusAvailability>().apply {
        NexusTransport.entries.forEach { put(it, defaultAvailability(it)) }
    }
    private val peopleListeners = CopyOnWriteArraySet<() -> Unit>()
    private val failureListeners = CopyOnWriteArraySet<(String) -> Unit>()
    @Volatile private var ownBeacon: String? = null
    @Volatile private var pending: Pending? = null
    @Volatile private var presenceSecret: ByteArray? = null

    private fun defaultAvailability(transport: NexusTransport) = when (transport) {
        NexusTransport.LAN, NexusTransport.BLE_GATT -> NexusAvailability.PAUSED
        // Reached through the BLE connector when both phones support it; not planned separately yet.
        NexusTransport.BLE_L2CAP -> NexusAvailability.NOT_IMPLEMENTED
        // Forming the group is still manual (Radar, Advanced); once it is up, the LAN adapter uses it.
        NexusTransport.WIFI_DIRECT -> NexusAvailability.NOT_IMPLEMENTED
        else -> NexusAvailability.NOT_IMPLEMENTED
    }

    fun availability(): Map<NexusTransport, NexusAvailability> = HashMap(availability)

    fun setAvailability(transport: NexusTransport, value: NexusAvailability) {
        if (availability.put(transport, value) != value) notifyPeople()
    }

    fun addPeopleListener(listener: () -> Unit) = peopleListeners.add(listener)
    fun removePeopleListener(listener: () -> Unit) = peopleListeners.remove(listener)
    fun addFailureListener(listener: (String) -> Unit) = failureListeners.add(listener)
    fun removeFailureListener(listener: (String) -> Unit) = failureListeners.remove(listener)

    private fun notifyPeople() = peopleListeners.forEach { runCatching { it() } }

    const val OWNER_APP = "app"
    const val OWNER_SERVICE = "service"
    private val holders = HashMap<String, Boolean>()

    /**
     * Starts the radar for [owner]. The app and the Always On service can hold Nexus at the same
     * time; it stays active until both let go. Only the app on screen opens this phone to
     * introductions: the background service talks to contacts only.
     */
    @Synchronized
    fun start(context: Context, open: Boolean, owner: String = OWNER_APP) {
        holders[owner] = open && owner == OWNER_APP
        active = true
        openToIntroductions = holders.values.any { it }
        refreshContacts(context)
        rearm()
        notifyPeople()
    }

    @Synchronized
    fun stop(owner: String = OWNER_APP) {
        holders.remove(owner)
        openToIntroductions = holders.values.any { it }
        if (holders.isNotEmpty()) {
            notifyPeople()
            return
        }
        active = false
        pending = null
        registry.clear()
        engine?.let { if (it.state().status == "listening") it.stop() }
        notifyPeople()
    }

    fun held(owner: String): Boolean = synchronized(this) { holders.containsKey(owner) }

    /** Contacts the planner may reach right now, keyed by fingerprint. Used by Always On. */
    @Synchronized
    fun nearbyContacts(): Map<String, DeviceRegistry.Person> =
        registry.people().filter { it.contact && !it.blocked && it.fingerprint != null }
            .associateBy { it.fingerprint!! }

    /** True while an attempt started by [connect] has not authenticated or failed yet. */
    val connecting: Boolean get() = pending != null

    fun refreshContacts(context: Context) {
        val contacts = ChatStore(context.applicationContext).use { store ->
            store.contacts().map { DeviceRegistry.Contact(it.fingerprint, it.alias, it.blocked) }
        }
        val secrets = WeshPresenceStore(context.applicationContext).use { store ->
            presenceSecret = store.localSecret()
            store.contactSecrets()
        }
        registry.setContacts(contacts, secrets)
    }

    /** This phone's current beacon, or null before [start]. Rotates every 15 minutes. */
    fun localAdvert(): PresenceBeacon.Advert? {
        val secret = presenceSecret ?: return null
        val flags = if (openToIntroductions) PresenceBeacon.FLAG_OPEN_TO_INTRODUCTIONS else 0
        return PresenceBeacon.advert(secret, clock(), flags).also { ownBeacon = it.id }
    }

    fun observe(sighting: NexusSighting) {
        if (!active) return
        // Our own LAN announcement comes back through discovery; ignore it.
        if (sighting.beacon != null && sighting.beacon.id == ownBeacon) return
        if (registry.observe(sighting) != null) notifyPeople()
    }

    fun prune() {
        if (registry.prune().isNotEmpty()) notifyPeople()
    }

    private fun usable(): Set<NexusTransport> =
        availability.filterValues { it == NexusAvailability.AVAILABLE }.keys

    /**
     * Connects to a person from the radar. Returns once the attempt starts; the session state
     * then moves to pairing (new person) or authenticated (contact).
     */
    @Synchronized
    fun connect(key: String) {
        val current = engine ?: error("Abre WESH para conectar.")
        val person = registry.person(key) ?: error("Esa persona ya no está cerca. Busca de nuevo.")
        check(!person.blocked) { "Bloqueaste a este contacto." }
        check(person.contact || person.openToIntroductions) {
            "Esa persona no está aceptando contactos nuevos ahora. Pídele que abra Radar en su teléfono."
        }
        val plan = planner.plan(person, LinkPlanner.Context(available = usable()))
        val transport = plan.primary ?: error("No hay un camino disponible ahora. Acércate o conéctate a la misma red Wi-Fi.")
        launch(current, person, transport)
    }

    private fun launch(current: WeshSessionEngine, person: DeviceRegistry.Person, transport: NexusTransport) {
        val sighting = person.sightings[transport] ?: error("Esa persona ya no está cerca. Busca de nuevo.")
        val pin = person.fingerprint?.takeIf { person.contact }
        pending = Pending(person.key, transport, sighting.endpoint)
        when (transport) {
            NexusTransport.LAN -> {
                val route = lanRoute ?: error("Conéctate a una red Wi-Fi para usar este camino.")
                current.start(pin, sighting.endpoint, false, false, route.network, PORT)
            }
            NexusTransport.BLE_GATT -> {
                val connector = bleConnector?.takeIf { uiForeground } ?: WeshNexusBle.connector ?: bleConnector
                    ?: error("Bluetooth no está listo.")
                current.stop()
                connector.connect(sighting.endpoint) { result ->
                    synchronized(this) {
                        val waiting = pending
                        if (waiting == null || waiting.key != person.key || waiting.transport != transport) {
                            result.getOrNull()?.close()
                            return@synchronized
                        }
                        result.fold(
                            { link -> runCatching { current.startBluetooth(pin, link) }.onFailure { link.close(); failed(waiting) } },
                            { failed(waiting) }
                        )
                    }
                }
            }
            else -> error("Ese camino todavía no está disponible.")
        }
    }

    /** An incoming Bluetooth link: run an introduction unless we started it ourselves. */
    fun incoming(link: WeshBleTransport.Link): Boolean {
        val current = engine ?: return false
        if (!active || !link.owner || pending != null) return false
        // With WESH closed, a contact's link never cuts the Always On session already running;
        // the planner rotates turns. Close it so the contact's phone retries later.
        if (!uiForeground && current.state().status in BUSY) {
            link.close()
            return false
        }
        current.startBluetooth(null, link, acceptNew = openToIntroductions)
        return true
    }

    private val BUSY = setOf("authenticated", "connecting", "pairing")

    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()

    /**
     * Engine state hook. The engine calls it while holding its own lock, so the work moves to
     * [worker]: the lock order stays Nexus -> engine everywhere.
     */
    fun sessionChanged(state: WeshSessionState) = worker.execute { handle(state) }

    /** Learns from success and failure, falls back to the next transport, and re-arms the listener. */
    @Synchronized
    private fun handle(state: WeshSessionState) {
        val waiting = pending
        when (state.status) {
            "authenticated" -> {
                if (waiting != null) {
                    planner.reportSuccess(waiting.key, waiting.transport)
                    state.peer?.let { registry.bind(waiting.transport, waiting.endpoint, it) }
                    pending = null
                    notifyPeople()
                }
            }
            "retrying" -> if (waiting != null && ++waiting.failures >= 2) failed(waiting)
            "idle" -> if (waiting == null) rearm()
        }
    }

    private fun failed(waiting: Pending) {
        planner.reportFailure(waiting.key, waiting.transport)
        val current = engine
        val person = registry.person(waiting.key)
        val next = person?.let {
            planner.plan(it, LinkPlanner.Context(available = usable() - waiting.transport)).primary
        }
        if (current != null && person != null && next != null) {
            runCatching { launch(current, person, next) }.onSuccess { return }
        }
        pending = null
        current?.stop()
        failureListeners.forEach { runCatching { it("No se pudo conectar con esa persona. Acércate e inténtalo de nuevo.") } }
    }

    /** Keeps an introduction listener on the LAN while the radar is active and the engine is free. */
    private fun rearm() {
        val current = engine ?: return
        val route = lanRoute ?: return
        if (!active || pending != null) return
        val status = current.state().status
        if (status != "idle" && status != "listening") return
        // A session someone opened by hand to wait for one contact is not ours to replace.
        if (status == "listening" && !current.waitingForIntroductions()) return
        runCatching { current.start(null, route.host, true, false, route.network, PORT, acceptNew = openToIntroductions) }
    }

    fun routeChanged(route: LanRoute?) {
        lanRoute = route
        setAvailability(NexusTransport.LAN, if (route == null) NexusAvailability.RADIO_OFF else NexusAvailability.AVAILABLE)
        synchronized(this) { rearm() }
    }
}
