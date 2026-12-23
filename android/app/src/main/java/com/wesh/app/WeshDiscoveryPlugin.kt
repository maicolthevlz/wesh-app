package com.wesh.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.PermissionState
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import com.getcapacitor.annotation.Permission
import com.getcapacitor.annotation.PermissionCallback

object WifiDirectLink {
    data class Link(val groupOwner: Boolean, val host: String)

    @Volatile
    var state: Link? = null
        private set

    internal fun update(link: Link?) {
        state = link
    }
}

@CapacitorPlugin(
    name = "WeshDiscovery",
    permissions = [
        Permission(alias = "wifiNearby", strings = [Manifest.permission.NEARBY_WIFI_DEVICES]),
        Permission(alias = "wifiLocation", strings = [
            Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION
        ])
    ]
)
class WeshDiscoveryPlugin : Plugin() {
    private companion object {
        const val PEER_MAX_AGE_MS = 120_000L
        const val CONNECT_TIMEOUT_MS = 45_000L
        const val DISCONNECT_TIMEOUT_MS = 10_000L
    }

    private val main = Handler(Looper.getMainLooper())
    private var starting: PluginCall? = null
    private var scan: Scan? = null
    private var stopCall: PluginCall? = null

    private class Scan(val manager: WifiP2pManager, val channel: WifiP2pManager.Channel) {
        lateinit var receiver: BroadcastReceiver
        var registered = false
        var active = false
        var stopping = false
        var revision = 0
        var connectionRevision = 0
        var connecting = false
        var connectCall: PluginCall? = null
        var disconnectCall: PluginCall? = null
        var linkDeadline: Runnable? = null
        val peers = mutableMapOf<String, Peer>()
        var deadline: Runnable? = null
    }

    private data class Peer(val id: String, val seen: Long)

    @PluginMethod
    fun startDiscovery(call: PluginCall) = onMain {
        val existing = scan
        if (starting != null || existing?.active == true || existing?.stopping == true ||
            existing?.connecting == true || existing?.disconnectCall != null ||
            WifiDirectLink.state != null
        ) {
            call.reject("Ya hay una operación de descubrimiento en curso.", "BUSY")
            return@onMain
        }
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)) {
            call.reject("Wi-Fi Direct no está disponible en este equipo.", "UNSUPPORTED")
            return@onMain
        }
        starting = call
        val alias = permissionAlias()
        if (getPermissionState(alias) == PermissionState.GRANTED) {
            beginScan(call)
        } else {
            requestPermissionForAlias(alias, call, "onDiscoveryPermission")
        }
    }

    @PermissionCallback
    private fun onDiscoveryPermission(call: PluginCall) = onMain {
        if (starting !== call) return@onMain
        if (getPermissionState(permissionAlias()) != PermissionState.GRANTED) {
            failStart(call, "PERMISSION_DENIED", "Se requiere permiso para buscar dispositivos.")
        } else {
            beginScan(call)
        }
    }

    private fun permissionAlias(): String =
        if (Build.VERSION.SDK_INT >= 33 && context.applicationInfo.targetSdkVersion >= 33) {
            "wifiNearby"
        } else {
            "wifiLocation"
        }

    @SuppressLint("MissingPermission")
    private fun beginScan(call: PluginCall) {
        if (!isLocationEnabled()) {
            failStart(call, "LOCATION_DISABLED", "Activa la ubicación en los ajustes de Android para buscar.")
            return
        }
        scan?.let { current ->
            discover(current, call)
            return
        }
        val manager = context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        if (manager == null) {
            failStart(call, "UNSUPPORTED", "Android no expuso el servicio Wi-Fi Direct.")
            return
        }
        var created: Scan? = null
        val channel = try {
            manager.initialize(context, Looper.getMainLooper()) {
                if (created != null && scan === created) {
                    interrupt("CHANNEL_LOST", "Se cerró el servicio Wi-Fi Direct.")
                }
            }
        } catch (exception: SecurityException) {
            failStart(call, "PERMISSION_DENIED", "Android rechazó el acceso a Wi-Fi Direct.")
            return
        }
        if (channel == null) {
            failStart(call, "CHANNEL_UNAVAILABLE", "No se pudo abrir el servicio Wi-Fi Direct.")
            return
        }
        val current = Scan(manager, channel)
        created = current
        scan = current
        current.receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (scan !== current) return
                when (intent.action) {
                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                        if (!isInitialStickyBroadcast) refreshLink(current)
                    }
                    WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                        if (current.active) requestPeers(current)
                    }
                    WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                        if (intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) ==
                            WifiP2pManager.WIFI_P2P_STATE_DISABLED
                        ) {
                            interrupt("WIFI_DISABLED", "Wi-Fi Direct se desactivó.")
                        }
                    }
                    WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION -> {
                        if (current.active && intent.getIntExtra(WifiP2pManager.EXTRA_DISCOVERY_STATE, -1) ==
                            WifiP2pManager.WIFI_P2P_DISCOVERY_STOPPED
                        ) {
                            discoveryEnded(current)
                        }
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                // These are Android's protected Wi-Fi P2P broadcasts.
                context.registerReceiver(current.receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(current.receiver, filter)
            }
            current.registered = true
            discover(current, call)
        } catch (_: SecurityException) {
            release(current)
            failStart(call, "PERMISSION_DENIED", "Android rechazó el acceso a Wi-Fi Direct.")
        }
    }

    @SuppressLint("MissingPermission")
    private fun discover(current: Scan, call: PluginCall) {
        current.peers.clear()
        try {
            setDeadline(current, 10_000) {
                interrupt("START_TIMEOUT", "Android no confirmó el inicio de la búsqueda.")
            }
            current.manager.discoverPeers(current.channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (scan !== current || starting !== call) return
                    starting = null
                    current.active = true
                    call.resolve()
                    emitState(true)
                    setDeadline(current, 45_000) { stop(current) }
                    requestPeers(current)
                }

                override fun onFailure(reason: Int) {
                    if (scan !== current || starting !== call) return
                    release(current)
                    failStart(call, reasonCode(reason), "Android rechazó el inicio de la búsqueda.")
                }
            })
        } catch (_: SecurityException) {
            release(current)
            failStart(call, "PERMISSION_DENIED", "Android rechazó el acceso a Wi-Fi Direct.")
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestPeers(current: Scan) {
        val revision = ++current.revision
        try {
            current.manager.requestPeers(current.channel) peerList@{ devices ->
                if (scan !== current || !current.active || current.revision != revision) {
                    return@peerList
                }
                val peers = JSArray()
                val now = SystemClock.elapsedRealtime()
                // Keep hardware addresses in memory only. The bridge receives scan-scoped IDs.
                current.peers.entries.removeAll { (_, peer) -> now - peer.seen >= PEER_MAX_AGE_MS }
                for (device in devices.deviceList) {
                    val address = device.deviceAddress.orEmpty()
                    if (address.isBlank()) continue
                    val id = current.peers[address]?.id ?: java.util.UUID.randomUUID().toString()
                    current.peers[address] = Peer(id, now)
                    peers.put(JSObject().put("id", id).put("name", device.deviceName.orEmpty()))
                }
                notifyListeners("peersChanged", JSObject().put("peers", peers))
            }
        } catch (_: SecurityException) {
            interrupt("PERMISSION_DENIED", "Se perdió el acceso a Wi-Fi Direct.")
        }
    }

    @PluginMethod
    fun stopDiscovery(call: PluginCall) = onMain {
        if (stopCall != null) {
            call.reject("La búsqueda ya se está deteniendo.", "BUSY")
            return@onMain
        }
        val pendingStart = starting
        pendingStart?.let { failStart(it, "CANCELLED", "Se canceló la búsqueda.") }
        val current = scan
        if (current == null || (!current.active && !current.stopping && pendingStart == null)) {
            call.resolve()
        } else {
            stopCall = call
            stop(current)
        }
    }

    @SuppressLint("MissingPermission")
    private fun stop(current: Scan) {
        if (current.stopping) return
        current.stopping = true
        discoveryEnded(current)
        setDeadline(current, 10_000) {
            finishStop(current, "STOP_TIMEOUT", "Android no confirmó el fin de la búsqueda.")
        }
        try {
            current.manager.stopPeerDiscovery(current.channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() = finishStop(current)
                override fun onFailure(reason: Int) = finishStop(
                    current, reasonCode(reason), "Android rechazó detener la búsqueda."
                )
            })
        } catch (_: SecurityException) {
            finishStop(current, "PERMISSION_DENIED", "Se perdió el acceso a Wi-Fi Direct.")
        }
    }

    private fun finishStop(current: Scan, code: String? = null, message: String = "") {
        if (scan !== current) return
        clearDeadline(current)
        current.stopping = false
        val call = stopCall
        stopCall = null
        if (code == null) {
            call?.resolve()
        } else if (call != null) {
            call.reject(message, code)
        } else {
            emitError(code, message)
        }
    }

    private fun interrupt(code: String, message: String) {
        val call = starting
        if (call != null) {
            failStart(call, code, message)
        } else {
            emitError(code, message)
        }
        stopCall?.reject(message, code)
        stopCall = null
        scan?.let { release(it, code, message) }
    }

    private fun discoveryEnded(current: Scan) {
        if (!current.active) return
        clearDeadline(current)
        current.active = false
        notifyListeners("peersChanged", JSObject().put("peers", JSArray()))
        emitState(false)
    }

    private fun release(
        current: Scan,
        code: String = "CANCELLED",
        message: String = "Se cerró la sesión de Wi-Fi Direct.",
        notify: Boolean = true
    ) {
        if (scan !== current) return
        scan = null
        clearDeadline(current)
        clearLinkDeadline(current)
        current.connectCall?.reject(message, code)
        current.disconnectCall?.reject(message, code)
        if (current.registered) context.unregisterReceiver(current.receiver)
        if (Build.VERSION.SDK_INT >= 27) current.channel.close()
        publishLink(null, notify)
        if (notify) {
            notifyListeners("peersChanged", JSObject().put("peers", JSArray()))
            emitState(false)
        }
    }

    private fun clearDeadline(current: Scan) {
        current.deadline?.let { main.removeCallbacks(it) }
        current.deadline = null
    }

    private fun setDeadline(current: Scan, delay: Long, action: () -> Unit) {
        clearDeadline(current)
        val task = Runnable { if (scan === current) action() }
        current.deadline = task
        main.postDelayed(task, delay)
    }

    @PluginMethod
    @SuppressLint("MissingPermission")
    fun connectPeer(call: PluginCall) = onMain {
        val current = scan
        val id = call.getString("id")
        val now = SystemClock.elapsedRealtime()
        val address = current?.peers?.entries?.firstOrNull { (_, peer) ->
            peer.id == id && now - peer.seen < PEER_MAX_AGE_MS
        }?.key
        if (current == null || address == null) {
            call.reject("Busca de nuevo y elige un dispositivo visible.", "PEER_EXPIRED")
            return@onMain
        }
        if (starting != null || current.stopping || current.connecting ||
            current.disconnectCall != null || WifiDirectLink.state != null
        ) {
            call.reject("Ya hay una operación de Wi-Fi Direct en curso.", "BUSY")
            return@onMain
        }
        if (getPermissionState(permissionAlias()) != PermissionState.GRANTED) {
            call.reject("Se requiere permiso para conectar por Wi-Fi Direct.", "PERMISSION_DENIED")
            return@onMain
        }
        current.connecting = true
        current.connectCall = call
        discoveryEnded(current)
        setLinkDeadline(current, CONNECT_TIMEOUT_MS) {
            failConnect(current, "CONNECT_TIMEOUT", "Android no confirmó el enlace Wi-Fi Direct.")
            cancelInvitation(current)
        }
        val config = WifiP2pConfig().apply { deviceAddress = address }
        try {
            current.manager.connect(current.channel, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (scan !== current || current.connectCall !== call) return
                    current.connectCall = null
                    call.resolve()
                    refreshLink(current)
                }

                override fun onFailure(reason: Int) {
                    if (scan !== current || current.connectCall !== call) return
                    failConnect(current, reasonCode(reason), "Android rechazó la invitación Wi-Fi Direct.")
                }
            })
        } catch (_: SecurityException) {
            failConnect(current, "PERMISSION_DENIED", "Android rechazó el acceso a Wi-Fi Direct.")
        }
    }

    @PluginMethod
    @SuppressLint("MissingPermission")
    fun disconnectPeer(call: PluginCall) = onMain {
        val current = scan
        if (current == null || (WifiDirectLink.state == null && !current.connecting)) {
            call.resolve()
            return@onMain
        }
        if (current.disconnectCall != null) {
            call.reject("Ya se está cerrando el enlace Wi-Fi Direct.", "BUSY")
            return@onMain
        }
        val hasGroup = WifiDirectLink.state != null
        current.connectCall?.reject("Se canceló la invitación Wi-Fi Direct.", "CANCELLED")
        current.connectCall = null
        current.connecting = false
        current.disconnectCall = call
        setLinkDeadline(current, DISCONNECT_TIMEOUT_MS) {
            finishDisconnect(current, "DISCONNECT_TIMEOUT", "Android no confirmó el cierre del enlace.")
        }
        val listener = object : WifiP2pManager.ActionListener {
            override fun onSuccess() = finishDisconnect(current)
            override fun onFailure(reason: Int) = finishDisconnect(
                current, reasonCode(reason), "Android rechazó cerrar el enlace Wi-Fi Direct."
            )
        }
        try {
            if (hasGroup) {
                current.manager.removeGroup(current.channel, listener)
            } else {
                current.manager.cancelConnect(current.channel, listener)
            }
        } catch (_: SecurityException) {
            finishDisconnect(current, "PERMISSION_DENIED", "Se perdió el acceso a Wi-Fi Direct.")
        }
    }

    @PluginMethod
    fun getLink(call: PluginCall) = onMain {
        call.resolve(linkData(WifiDirectLink.state))
    }

    @SuppressLint("MissingPermission")
    private fun refreshLink(current: Scan) {
        val revision = ++current.connectionRevision
        try {
            current.manager.requestConnectionInfo(current.channel) { info ->
                if (scan !== current || current.connectionRevision != revision ||
                    current.disconnectCall != null
                ) return@requestConnectionInfo
                val host = info?.groupOwnerAddress?.hostAddress
                if (info == null || !info.groupFormed || host.isNullOrBlank()) {
                    publishLink(null)
                    return@requestConnectionInfo
                }
                starting?.let { failStart(it, "BUSY", "Android estableció un enlace Wi-Fi Direct.") }
                current.connecting = false
                clearLinkDeadline(current)
                discoveryEnded(current)
                publishLink(WifiDirectLink.Link(info.isGroupOwner, host))
                current.connectCall?.resolve()
                current.connectCall = null
            }
        } catch (_: SecurityException) {
            interrupt("PERMISSION_DENIED", "Se perdió el acceso a Wi-Fi Direct.")
        }
    }

    private fun finishDisconnect(current: Scan, code: String? = null, message: String = "") {
        if (scan !== current) return
        val call = current.disconnectCall ?: return
        current.disconnectCall = null
        clearLinkDeadline(current)
        if (code == null) {
            call.resolve()
        } else {
            call.reject(message, code)
        }
        refreshLink(current)
    }

    private fun failConnect(current: Scan, code: String, message: String) {
        current.connecting = false
        clearLinkDeadline(current)
        val call = current.connectCall
        current.connectCall = null
        if (call != null) call.reject(message, code) else emitError(code, message)
    }

    @SuppressLint("MissingPermission")
    private fun cancelInvitation(current: Scan) {
        try {
            current.manager.cancelConnect(current.channel, null)
        } catch (_: SecurityException) {
            // The caller already received a connection failure.
        }
    }

    private fun setLinkDeadline(current: Scan, delay: Long, action: () -> Unit) {
        clearLinkDeadline(current)
        val task = Runnable { if (scan === current) action() }
        current.linkDeadline = task
        main.postDelayed(task, delay)
    }

    private fun clearLinkDeadline(current: Scan) {
        current.linkDeadline?.let { main.removeCallbacks(it) }
        current.linkDeadline = null
    }

    private fun publishLink(link: WifiDirectLink.Link?, notify: Boolean = true) {
        if (WifiDirectLink.state == link) return
        WifiDirectLink.update(link)
        if (notify) notifyListeners("p2pLinkChanged", linkData(link))
    }

    private fun linkData(link: WifiDirectLink.Link?): JSObject =
        if (link == null) {
            JSObject().put("connected", false)
        } else {
            JSObject().put("connected", true).put("groupOwner", link.groupOwner).put("host", link.host)
        }

    private fun failStart(call: PluginCall, code: String, message: String) {
        if (starting !== call) return
        starting = null
        call.reject(message, code)
    }

    private fun emitState(active: Boolean) {
        notifyListeners("discoveryStateChanged", JSObject().put("active", active))
    }

    private fun emitError(code: String, message: String) {
        notifyListeners("discoveryError", JSObject().put("code", code).put("message", message))
    }

    private fun reasonCode(reason: Int): String = when (reason) {
        WifiP2pManager.P2P_UNSUPPORTED -> "UNSUPPORTED"
        WifiP2pManager.BUSY -> "BUSY"
        else -> "WIFI_DIRECT_ERROR"
    }

    private fun isLocationEnabled(): Boolean = if (Build.VERSION.SDK_INT >= 28) {
        context.getSystemService(LocationManager::class.java)?.isLocationEnabled == true
    } else {
        Settings.Secure.getInt(context.contentResolver, Settings.Secure.LOCATION_MODE, 0) != 0
    }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else main.post { action() }
    }

    override fun handleOnDestroy() = onMain {
        starting?.let { failStart(it, "CANCELLED", "La actividad se cerró.") }
        stopCall?.reject("La actividad se cerró.", "CANCELLED")
        stopCall = null
        scan?.let { current ->
            try {
                current.manager.stopPeerDiscovery(current.channel, null)
                when {
                    WifiDirectLink.state != null -> current.manager.removeGroup(current.channel, null)
                    current.connecting -> cancelInvitation(current)
                }
            } catch (_: SecurityException) {
                // The channel still needs to be closed after a permission revocation.
            }
            release(current, notify = false)
        }
    }
}
