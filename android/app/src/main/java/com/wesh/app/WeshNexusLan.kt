package com.wesh.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.wesh.app.nexus.NexusSighting
import com.wesh.app.nexus.NexusTransport
import com.wesh.app.nexus.PresenceBeacon
import java.net.Inet4Address
import java.util.UUID

/**
 * LAN adapter for Nexus 2.0: announces this phone with DNS-SD and finds other WESH phones on the
 * same Wi-Fi network, with no address typed by anyone.
 *
 * The announcement carries only the rotating presence beacon (TXT "b"), never a name or a
 * fingerprint, so people who are not contacts see an anonymous phone until they pair. Runs only
 * while the app is on screen or the Always On service (Block B) holds it.
 *
 * With no Wi-Fi network but a Wi-Fi Direct group up, the group is used as the local network: both
 * phones announce and look for each other on it, so contacts are recognised and connected with no
 * router and no mobile data. Whether Android carries DNS-SD over the Wi-Fi Direct interface depends
 * on the phone; this path still needs to be checked between two real phones.
 */
internal class WeshNexusLan private constructor(private val context: Context) {
    companion object {
        private var shared: WeshNexusLan? = null
        private val owners = HashSet<String>()

        /** One LAN announcement per phone, shared by the app and the Always On service. */
        @Synchronized
        fun acquire(context: Context, owner: String) {
            val lan = shared ?: WeshNexusLan(context.applicationContext).also { shared = it }
            if (owners.add(owner) && owners.size == 1) lan.start()
        }

        @Synchronized
        fun release(owner: String) {
            if (owners.remove(owner) && owners.isEmpty()) shared?.stop()
        }

        const val TYPE = "_wesh-nexus._tcp."
        private const val TICK_MS = 5_000L
        private const val RESOLVE_TIMEOUT_MS = 8_000L
        /** Re-resolve known phones well inside the registry's 30 s lifetime and on beacon rotation. */
        private const val REFRESH_MS = 15_000L
    }

    private val main = Handler(Looper.getMainLooper())
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val serviceName = "Wesh-" + UUID.randomUUID().toString().take(12)
    private var running = false
    private var route: WeshNexus.LanRoute? = null
    private var registration: NsdManager.RegistrationListener? = null
    private var announced: String? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private var multicast: WifiManager.MulticastLock? = null
    private val queue = ArrayDeque<NsdServiceInfo>()
    private val known = linkedMapOf<String, NsdServiceInfo>()
    private var refreshedAt = 0L
    private var resolving: NsdServiceInfo? = null
    private var resolveStarted = 0L

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            runCatching { reconcile() }
            WeshNexus.prune()
            main.postDelayed(this, TICK_MS)
        }
    }

    private fun start() {
        main.post {
            if (running) return@post
            running = true
            main.post(tick)
        }
    }

    private fun stop() {
        main.post { shutdown() }
    }

    private fun shutdown() {
        running = false
        main.removeCallbacks(tick)
        unregister()
        stopDiscovery()
        route = null
        WeshNexus.routeChanged(null)
    }

    private fun reconcile() {
        val next = wifiRoute() ?: directRoute()
        if (next != route) {
            unregister()
            stopDiscovery()
            route = next
            WeshNexus.routeChanged(next)
        }
        if (next == null) return
        val advert = WeshNexus.localAdvert()?.let(PresenceBeacon::encodeText) ?: return
        if (advert != announced || registration == null) announce(advert, next.network)
        if (discovery == null) discover()
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - refreshedAt >= REFRESH_MS) {
            refreshedAt = now
            known.values.forEach(::enqueue)
        }
        resolveNext()
    }

    @Suppress("DEPRECATION")
    private fun wifiRoute(): WeshNexus.LanRoute? = connectivity.allNetworks.firstNotNullOfOrNull { network ->
        val caps = connectivity.getNetworkCapabilities(network) ?: return@firstNotNullOfOrNull null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return@firstNotNullOfOrNull null
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@firstNotNullOfOrNull null
        val address = connectivity.getLinkProperties(network)?.linkAddresses?.firstOrNull {
            it.address is Inet4Address && (it.address.isSiteLocalAddress || it.address.isLinkLocalAddress)
        }
        address?.address?.hostAddress?.let { WeshNexus.LanRoute(it, network) }
    }

    /** This phone's address in the Wi-Fi Direct group, while there is one. */
    private fun directRoute(): WeshNexus.LanRoute? {
        if (WifiDirectLink.state == null) return null
        val address = runCatching {
            java.net.NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && it.name.startsWith("p2p") }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
        }.getOrNull() ?: return null
        return address.hostAddress?.let { WeshNexus.LanRoute(it, null) }
    }

    private fun announce(advert: String, network: Network?) {
        unregister()
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) = Unit
            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
                main.post { if (registration === this) { registration = null; announced = null } }
            }
        }
        val info = NsdServiceInfo().apply {
            serviceType = TYPE
            serviceName = this@WeshNexusLan.serviceName
            port = WeshNexus.PORT
            setAttribute("b", advert)
            if (Build.VERSION.SDK_INT >= 33) setNetwork(network)
        }
        registration = listener
        announced = advert
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { registration = null; announced = null }
    }

    private fun unregister() {
        registration?.let { runCatching { nsd.unregisterService(it) } }
        registration = null
        announced = null
    }

    private fun discover() {
        multicast = context.getSystemService(WifiManager::class.java)
            ?.createMulticastLock("wesh-nexus")?.apply { setReferenceCounted(false); acquire() }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, code: Int) {
                main.post { if (discovery === this) discovery = null }
            }
            override fun onStopDiscoveryFailed(serviceType: String, code: Int) = Unit
            override fun onServiceFound(info: NsdServiceInfo) {
                main.post {
                    if (discovery !== this || info.serviceName == serviceName) return@post
                    if (known.size < 64) known[info.serviceName] = info
                    enqueue(info)
                    resolveNext()
                }
            }
            override fun onServiceLost(info: NsdServiceInfo) {
                main.post { known.remove(info.serviceName) }
            }
        }
        discovery = listener
        runCatching { nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { discovery = null }
    }

    private fun enqueue(info: NsdServiceInfo) {
        if (queue.none { it.serviceName == info.serviceName } && queue.size < 32) queue.addLast(info)
    }

    private fun stopDiscovery() {
        discovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        discovery = null
        queue.clear()
        known.clear()
        resolving = null
        multicast?.let { runCatching { it.release() } }
        multicast = null
    }

    /** Android resolves one service at a time on older releases, so resolution is serialized. */
    @Suppress("DEPRECATION")
    private fun resolveNext() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (resolving != null && now - resolveStarted < RESOLVE_TIMEOUT_MS) return
        val next = queue.removeFirstOrNull() ?: run { resolving = null; return }
        resolving = next
        resolveStarted = now
        runCatching {
            nsd.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, code: Int) {
                    main.post { done(next) }
                }
                override fun onServiceResolved(info: NsdServiceInfo) {
                    main.post {
                        found(info)
                        done(next)
                    }
                }
            })
        }.onFailure { resolving = null }
    }

    private fun done(info: NsdServiceInfo) {
        if (resolving === info) resolving = null
        if (running) resolveNext()
    }

    @Suppress("DEPRECATION")
    private fun found(info: NsdServiceInfo) {
        val address = info.host as? Inet4Address ?: return
        if (!(address.isSiteLocalAddress || address.isLinkLocalAddress) || info.port != WeshNexus.PORT) return
        val host = address.hostAddress ?: return
        if (host == route?.host) return
        val advert = PresenceBeacon.decodeText(info.attributes["b"]?.toString(Charsets.US_ASCII)) ?: return
        WeshNexus.observe(NexusSighting(NexusTransport.LAN, host, advert, System.currentTimeMillis()))
    }
}
