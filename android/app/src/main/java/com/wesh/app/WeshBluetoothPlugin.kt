package com.wesh.app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.os.PowerManager
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.PermissionState
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import com.getcapacitor.annotation.Permission
import com.getcapacitor.annotation.PermissionCallback
import com.wesh.app.nexus.NexusAvailability
import com.wesh.app.nexus.NexusSighting
import com.wesh.app.nexus.NexusTransport
import com.wesh.app.nexus.PresenceBeacon
import java.util.UUID

@CapacitorPlugin(
    name = "WeshBluetooth",
    permissions = [
        Permission(alias = "bleNearby", strings = [
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT
        ]),
        Permission(alias = "bleLocation", strings = [
            Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION
        ])
    ]
)
class WeshBluetoothPlugin : Plugin() {
    private companion object {
        val DISCOVERY_SERVICE = ParcelUuid.fromString("1ac41963-45b3-4435-a9b8-c2bc079503ef")
        const val SCAN_WINDOW_MS = 45_000L
        const val START_TIMEOUT_MS = 10_000L
        const val PEER_TTL_MS = 10_000L
        const val PRUNE_INTERVAL_MS = 2_000L
        const val RADAR = "radar"
    }

    private class Peer(val id: String, val device: BluetoothDevice, var seen: Long, var rssi: Int, var coded: Boolean, var connectable: Boolean)

    private class Discovery(val scanner: BluetoothLeScanner, val advertiser: BluetoothLeAdvertiser?, val capabilities: WeshBleCapabilities) {
        lateinit var scanCallback: ScanCallback
        lateinit var advertiseCallback: AdvertiseCallback
        var scanning = false
        var extendedScanning = false
        var extendedAdvertising = false
        var legacyAdvertising = false
        var extendedCallback: AdvertisingSetCallback? = null
        var probe: WeshGattProbe? = null
        var probeReady = false
        var deadline: Runnable? = null
        var pruneTask: Runnable? = null
        val peers = mutableMapOf<BluetoothDevice, Peer>()
    }

    private val main = Handler(Looper.getMainLooper())
    private var starting: PluginCall? = null
    private var discovery: Discovery? = null
    private var connecting: WeshGattConnection? = null
    private var retainedProbe: WeshGattProbe? = null
    private var foreground = true

    override fun load() {
        WeshNexus.bleConnector = WeshNexus.BleConnector { endpoint, done -> onMain { connectEndpoint(endpoint, done) } }
        WeshBleTransport.onLink = { link -> WeshNexus.incoming(link) }
        WeshNexus.uiForeground = true
        WeshBleTransport.onStateChanged = {
            onMain {
                // With WESH closed, only the Always On service may keep a Bluetooth link open.
                if (!foreground && WeshBleTransport.state != null && !alwaysOnHolds()) {
                    WeshBleTransport.disconnect()
                    return@onMain
                }
                notifyListeners("bleLinkChanged", linkData())
                if (WeshBleTransport.state == null) {
                    retainedProbe?.close()
                    retainedProbe = null
                }
            }
        }
    }

    @PluginMethod
    fun startDiscovery(call: PluginCall) = onMain {
        if (!foreground) {
            call.reject("Abre WESH para empezar la búsqueda Bluetooth.", "NOT_FOREGROUND")
            return@onMain
        }
        if (starting != null || discovery != null || connecting != null || WeshBleTransport.state != null) {
            call.reject("Ya hay una búsqueda Bluetooth en curso.", "BUSY")
            return@onMain
        }
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
            call.reject("Este dispositivo no admite Bluetooth LE.", "UNSUPPORTED")
            return@onMain
        }
        starting = call
        val alias = permissionAlias()
        if (getPermissionState(alias) == PermissionState.GRANTED) {
            beginDiscovery(call)
        } else {
            requestPermissionForAlias(alias, call, "onBluetoothPermission")
        }
    }

    @PermissionCallback
    private fun onBluetoothPermission(call: PluginCall) = onMain {
        if (starting !== call) return@onMain
        if (getPermissionState(permissionAlias()) == PermissionState.GRANTED) {
            beginDiscovery(call)
        } else {
            WeshNexus.setAvailability(NexusTransport.BLE_GATT, NexusAvailability.NO_PERMISSION)
            rejectStart("PERMISSION_DENIED", "Se requiere permiso para buscar dispositivos Bluetooth.")
        }
    }

    /** The onboarding's permission step: asks for nearby devices without starting a search. */
    @PluginMethod
    fun requestNearby(call: PluginCall) {
        if (getPermissionState(permissionAlias()) == PermissionState.GRANTED) {
            call.resolve(JSObject().put("state", "granted"))
        } else {
            requestPermissionForAlias(permissionAlias(), call, "onNearbyPermission")
        }
    }

    @PermissionCallback
    private fun onNearbyPermission(call: PluginCall) {
        val granted = getPermissionState(permissionAlias()) == PermissionState.GRANTED
        call.resolve(JSObject().put("state", if (granted) "granted" else "denied"))
    }

    private fun permissionAlias(): String =
        if (Build.VERSION.SDK_INT >= 31) "bleNearby" else "bleLocation"

    @SuppressLint("MissingPermission")
    private fun beginDiscovery(call: PluginCall) {
        try {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            if (adapter == null) {
                WeshNexus.setAvailability(NexusTransport.BLE_GATT, NexusAvailability.UNSUPPORTED)
                rejectStart("BLUETOOTH_UNAVAILABLE", "Android no expuso el adaptador Bluetooth.")
                return
            }
            val scanner = adapter.bluetoothLeScanner
            if (scanner == null) {
                WeshNexus.setAvailability(NexusTransport.BLE_GATT, NexusAvailability.RADIO_OFF)
                rejectStart("BLUETOOTH_UNAVAILABLE", "Enciende Bluetooth en los ajustes de Android.")
                return
            }
            val advertiser = adapter.bluetoothLeAdvertiser
            val capabilities = if (Build.VERSION.SDK_INT >= 26) WeshBleCapabilities(
                adapter.isLeCodedPhySupported, adapter.isLe2MPhySupported, adapter.isLeExtendedAdvertisingSupported
            ) else WeshBleCapabilities(false, false, false)
            val current = Discovery(scanner, advertiser, capabilities)
            current.advertiseCallback = object : AdvertiseCallback() {
                override fun onStartSuccess(settingsInEffect: AdvertiseSettings) = onMain {
                    if (discovery === current && starting === call) {
                        current.legacyAdvertising = true
                        startScan(current, call)
                    }
                }

                override fun onStartFailure(errorCode: Int) = onMain {
                    if (discovery !== current || starting !== call) return@onMain
                    if (current.probeReady) {
                        current.probeReady = false
                        current.probe?.close()
                        current.probe = null
                        startLegacyAdvertising(current)
                    } else {
                        // Even when advertising fails, keep receive-only discovery.
                        startScan(current, call)
                    }
                }
            }
            discovery = current
            // The background radio steps aside so the phone never runs two GATT servers.
            WeshNexusBle.yield(RADAR)
            setDeadline(current, START_TIMEOUT_MS) {
                fail(current, "START_TIMEOUT", "Android no confirmó el anuncio Bluetooth.")
            }
            if (advertiser == null) startScan(current, call)
            else if (Build.VERSION.SDK_INT >= 26) {
                val probe = WeshGattProbe(context.applicationContext, capabilities)
                current.probe = probe
                probe.open { ready ->
                    if (discovery === current && starting === call) {
                        current.probeReady = ready
                        startLegacyAdvertising(current)
                    }
                }
            } else startLegacyAdvertising(current)
        } catch (_: SecurityException) {
            rejectStart("PERMISSION_DENIED", "Android rechazó el acceso Bluetooth.")
            finishDiscovery()
        } catch (_: IllegalStateException) {
            rejectStart("BLUETOOTH_UNAVAILABLE", "Bluetooth se desactivó durante el inicio.")
            finishDiscovery()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLegacyAdvertising(current: Discovery) {
        try {
            val settings = AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                .setConnectable(current.probeReady)
                .setTimeout(SCAN_WINDOW_MS.toInt() + START_TIMEOUT_MS.toInt())
                .build()
            val response = scanResponse()
            if (response == null) current.advertiser?.startAdvertising(settings, advertisement(), current.advertiseCallback)
            else current.advertiser?.startAdvertising(settings, advertisement(), response, current.advertiseCallback)
        } catch (_: RuntimeException) {
            starting?.let { startScan(current, it) }
        }
    }

    private fun advertisement() = AdvertiseData.Builder()
        .addServiceUuid(DISCOVERY_SERVICE)
        .setIncludeDeviceName(false)
        .setIncludeTxPowerLevel(false)
        .build()

    /** Nexus presence beacon (10 bytes, no name or fingerprint). Legacy adverts carry it in the scan response. */
    private fun beacon(): ByteArray? = if (WeshNexus.active) WeshNexus.localAdvert()?.let(PresenceBeacon::encode) else null

    private fun scanResponse(): AdvertiseData? = beacon()?.let {
        AdvertiseData.Builder().setIncludeDeviceName(false).setIncludeTxPowerLevel(false)
            .addServiceData(DISCOVERY_SERVICE, it).build()
    }

    private fun extendedAdvertisement(): AdvertiseData = beacon()?.let {
        AdvertiseData.Builder().addServiceUuid(DISCOVERY_SERVICE).setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false).addServiceData(DISCOVERY_SERVICE, it).build()
    } ?: advertisement()

    @SuppressLint("MissingPermission")
    private fun startScan(current: Discovery, call: PluginCall) {
        if (!launchScan(current, WeshRangePolicy.extendedScan(current.capabilities)) && discovery === current) return
        if (discovery !== current) return
        starting = null
        call.resolve()
        if (WeshRangePolicy.extendedScan(current.capabilities)) startExtendedAdvertising(current)
        emitDiscovery(current)
        WeshNexus.setAvailability(NexusTransport.BLE_GATT, NexusAvailability.AVAILABLE)
        setDeadline(current, SCAN_WINDOW_MS) { finishDiscovery() }
        schedulePrune(current)
    }

    @SuppressLint("MissingPermission")
    private fun launchScan(current: Discovery, extended: Boolean): Boolean {
        val filter = ScanFilter.Builder().setServiceUuid(DISCOVERY_SERVICE).build()
        val saving = context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
        val builder = ScanSettings.Builder().setScanMode(
            if (saving) ScanSettings.SCAN_MODE_BALANCED else ScanSettings.SCAN_MODE_LOW_LATENCY)
        if (Build.VERSION.SDK_INT >= 26 && extended) builder.setLegacy(false).setPhy(
            if (current.capabilities.coded) ScanSettings.PHY_LE_ALL_SUPPORTED else BluetoothDevice.PHY_LE_1M)
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) = onMain {
                if (current.scanCallback === this) receive(current, result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) = onMain {
                if (current.scanCallback === this) results.forEach { receive(current, it) }
            }

            override fun onScanFailed(errorCode: Int) = onMain {
                if (discovery !== current || current.scanCallback !== this) return@onMain
                if (extended) {
                    bestEffort { current.scanner.stopScan(this) }
                    launchScan(current, false)
                    if (discovery === current) emitDiscovery(current)
                } else fail(current, "BLE_SCAN_FAILED", "Android rechazó el escaneo Bluetooth.")
            }
        }
        current.scanCallback = callback
        current.extendedScanning = extended
        return try {
            current.scanning = true
            current.scanner.startScan(listOf(filter), builder.build(), callback)
            true
        } catch (_: RuntimeException) {
            current.scanning = false
            if (extended) launchScan(current, false)
            else {
                fail(current, "BLE_SCAN_FAILED", "Android no pudo escanear Bluetooth.")
                false
            }
        }
    }

    @SuppressLint("MissingPermission", "NewApi")
    private fun startExtendedAdvertising(current: Discovery) {
        if (Build.VERSION.SDK_INT < 26) return
        val advertiser = current.advertiser ?: return
        val callback = object : AdvertisingSetCallback() {
            override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) = onMain {
                if (discovery !== current) {
                    bestEffort { advertiser.stopAdvertisingSet(this) }
                } else {
                    current.extendedAdvertising = status == ADVERTISE_SUCCESS && set != null
                    emitDiscovery(current)
                }
            }
            override fun onAdvertisingEnabled(set: AdvertisingSet?, enabled: Boolean, status: Int) = onMain {
                if (discovery === current && status == ADVERTISE_SUCCESS) {
                    current.extendedAdvertising = enabled
                    emitDiscovery(current)
                }
            }
            override fun onAdvertisingSetStopped(set: AdvertisingSet?) = onMain {
                if (discovery === current) {
                    current.extendedAdvertising = false
                    emitDiscovery(current)
                }
            }
        }
        current.extendedCallback = callback
        try {
            val primary = if (current.capabilities.coded) BluetoothDevice.PHY_LE_CODED else BluetoothDevice.PHY_LE_1M
            val secondary = if (current.capabilities.coded) BluetoothDevice.PHY_LE_CODED
                else if (current.capabilities.twoM) BluetoothDevice.PHY_LE_2M else BluetoothDevice.PHY_LE_1M
            val params = AdvertisingSetParameters.Builder().setLegacyMode(false)
                .setConnectable(current.probeReady).setScannable(false)
                .setPrimaryPhy(primary).setSecondaryPhy(secondary)
                .setInterval(AdvertisingSetParameters.INTERVAL_MEDIUM)
                .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_MEDIUM).build()
            advertiser.startAdvertisingSet(params, extendedAdvertisement(), null, null, null,
                (SCAN_WINDOW_MS / 10).toInt(), 0, callback)
        } catch (_: RuntimeException) {
            current.extendedAdvertising = false
            // The legacy advertisement and scan remain active.
        }
    }

    private fun emitDiscovery(current: Discovery) {
        notifyListeners("discoveryStateChanged", JSObject().put("active", true)
            .put("codedSupported", current.capabilities.coded)
            .put("twoMSupported", current.capabilities.twoM)
            .put("extendedSupported", current.capabilities.extended)
            .put("legacyAdvertising", current.legacyAdvertising)
            .put("extendedScan", current.extendedScanning)
            .put("extendedAdvertising", current.extendedAdvertising))
    }

    private fun receive(current: Discovery, result: ScanResult) {
        if (discovery !== current || !current.scanning) return
        if (result.scanRecord?.serviceUuids?.contains(DISCOVERY_SERVICE) != true) return
        val seen = SystemClock.elapsedRealtime()
        val coded = Build.VERSION.SDK_INT >= 26 &&
            (result.primaryPhy == BluetoothDevice.PHY_LE_CODED || result.secondaryPhy == BluetoothDevice.PHY_LE_CODED)
        val connectable = Build.VERSION.SDK_INT >= 26 && result.isConnectable
        val beacon = PresenceBeacon.decode(result.scanRecord?.getServiceData(DISCOVERY_SERVICE))
        WeshNexus.observe(NexusSighting(NexusTransport.BLE_GATT, result.device.address, beacon,
            System.currentTimeMillis(), result.rssi, connectable || Build.VERSION.SDK_INT < 26))
        val known = current.peers[result.device]
        if (known != null) {
            known.seen = seen
            known.rssi = result.rssi
            known.coded = known.coded || coded
            known.connectable = known.connectable || connectable
        } else {
            if (current.peers.size >= 100) return
            current.peers[result.device] = Peer(UUID.randomUUID().toString(), result.device, seen, result.rssi, coded, connectable)
            emitPeers(current.peers.values)
        }
    }

    @PluginMethod
    fun measurePeer(call: PluginCall) = onMain {
        val current = discovery
        val peer = current?.peers?.values?.firstOrNull { it.id == call.getString("id") }
        val probe = current?.probe
        if (peer == null || probe == null || !peer.connectable || current?.probeReady != true ||
            connecting != null || WeshBleTransport.state != null
        ) {
            call.reject("El dispositivo no ofrece un enlace de prueba disponible.")
            return@onMain
        }
        probe.measure(peer.device, peer.rssi) { result ->
            result.fold({ measurement ->
                call.resolve(JSObject().put("rssi", measurement.rssi)
                    .put("txPhy", measurement.txPhy).put("rxPhy", measurement.rxPhy)
                    .put("preference", measurement.preference.name))
            }, { error -> call.reject(error.message ?: "No se pudo medir el enlace.") })
        }
    }

    @PluginMethod
    fun connectPeer(call: PluginCall) = onMain {
        val current = discovery
        val peer = current?.peers?.values?.firstOrNull { it.id == call.getString("id") &&
            SystemClock.elapsedRealtime() - it.seen < PEER_TTL_MS }
        if (!foreground || peer == null || !peer.connectable) {
            call.reject("Busca de nuevo y elige un dispositivo Bluetooth conectable.", "PEER_EXPIRED")
            return@onMain
        }
        if (connecting != null || WeshBleTransport.state != null) {
            call.reject("Ya hay un enlace Bluetooth en curso.", "BUSY")
            return@onMain
        }
        if (getPermissionState(permissionAlias()) != PermissionState.GRANTED) {
            call.reject("Se requiere permiso Bluetooth para conectar.", "PERMISSION_DENIED")
            return@onMain
        }
        val candidate = WeshGattConnection(context.applicationContext, peer.device, call.getBoolean("forceGatt") == true)
        connecting = candidate
        candidate.open { result ->
            if (connecting !== candidate) {
                result.getOrNull()?.close()
                call.reject("Se canceló el enlace Bluetooth.", "CANCELLED")
                return@open
            }
            connecting = null
            result.fold({ link ->
                if (WeshBleTransport.publish(link)) {
                    call.resolve(linkData())
                    finishDiscovery()
                } else {
                    link.close()
                    call.reject("Ya hay otro enlace activo.", "BUSY")
                }
            }, { failure -> call.reject(failure.message ?: "No se pudo conectar por Bluetooth.", "CONNECT_FAILED") })
        }
    }

    /** Nexus connector: opens a GATT/L2CAP link to a radar endpoint without asking anyone to pick a radio. */
    @SuppressLint("MissingPermission")
    private fun connectEndpoint(endpoint: String, done: (Result<WeshBleTransport.Link>) -> Unit) {
        val failure = { message: String -> done(Result.failure(IllegalStateException(message))) }
        if (!foreground) return failure("Abre WESH para conectar.")
        if (connecting != null || WeshBleTransport.state != null) return failure("Ya hay un enlace Bluetooth en curso.")
        if (getPermissionState(permissionAlias()) != PermissionState.GRANTED) return failure("Falta el permiso Bluetooth.")
        val device = discovery?.peers?.keys?.firstOrNull { it.address == endpoint }
            ?: runCatching {
                context.getSystemService(BluetoothManager::class.java)?.adapter?.getRemoteDevice(endpoint)
            }.getOrNull()
            ?: return failure("Esa persona ya no está cerca.")
        val candidate = WeshGattConnection(context.applicationContext, device, false)
        connecting = candidate
        candidate.open { result ->
            onMain {
                if (connecting !== candidate) {
                    result.getOrNull()?.close()
                    failure("Se canceló el enlace Bluetooth.")
                    return@onMain
                }
                connecting = null
                result.fold({ link ->
                    if (WeshBleTransport.publish(link)) {
                        finishDiscovery()
                        done(Result.success(link))
                    } else {
                        link.close()
                        failure("Ya hay otro enlace activo.")
                    }
                }, { error -> done(Result.failure(error)) })
            }
        }
    }

    @PluginMethod
    fun disconnectPeer(call: PluginCall) = onMain {
        disconnect()
        call.resolve(linkData())
    }

    @PluginMethod
    fun getLink(call: PluginCall) = onMain { call.resolve(linkData()) }

    private fun linkData(): JSObject {
        val link = WeshBleTransport.state
        return if (link == null) JSObject().put("connected", false)
        else JSObject().put("connected", true).put("owner", link.owner).put("kind", link.kind)
    }

    private fun disconnect() {
        val pending = connecting
        connecting = null
        pending?.close()
        WeshBleTransport.disconnect()
        retainedProbe?.close()
        retainedProbe = null
    }

    private fun alwaysOnHolds() = WeshNexus.held(WeshNexus.OWNER_SERVICE)

    /**
     * Leaving the screen. Without Always On every link closes as before. With it, a live link
     * belongs to the background session: it stays open, and the Radar's server is handed to the
     * background radio until that link ends.
     */
    private fun leave() {
        if (!alwaysOnHolds()) return disconnect()
        val pending = connecting
        connecting = null
        pending?.close()
        val probe = retainedProbe ?: discovery?.probe?.takeIf { it.hasActiveStream }
        if (probe != null) {
            if (discovery?.probe === probe) discovery?.probe = null
            retainedProbe = null
            if (WeshBleTransport.state == null || !WeshNexusBle.adopt(probe)) probe.close()
        }
    }

    private fun schedulePrune(current: Discovery) {
        val tick = Runnable {
            if (discovery !== current) return@Runnable
            val threshold = SystemClock.elapsedRealtime() - PEER_TTL_MS
            current.peers.values.removeAll { it.seen < threshold }
            emitPeers(current.peers.values)
            schedulePrune(current)
        }
        current.pruneTask = tick
        main.postDelayed(tick, PRUNE_INTERVAL_MS)
    }

    private fun emitPeers(peers: Collection<Peer>) {
        val list = JSArray()
        // Device objects are scan-local keys. Nothing in the event identifies native hardware.
        for (peer in peers) list.put(JSObject().put("id", peer.id).put("name", "")
            .put("rssi", peer.rssi).put("coded", peer.coded).put("connectable", peer.connectable))
        notifyListeners("peersChanged", JSObject().put("peers", list))
    }

    @PluginMethod
    fun stopDiscovery(call: PluginCall) = onMain {
        rejectStart("CANCELLED", "Se canceló la búsqueda Bluetooth.")
        finishDiscovery()
        call.resolve()
    }

    private fun fail(current: Discovery, code: String, message: String) {
        if (discovery !== current) return
        if (starting != null) {
            rejectStart(code, message)
        } else {
            notifyListeners("discoveryError", JSObject().put("code", code).put("message", message))
        }
        finishDiscovery()
    }

    private fun rejectStart(code: String, message: String) {
        val call = starting
        starting = null
        call?.reject(message, code)
    }

    @SuppressLint("MissingPermission")
    private fun finishDiscovery(notify: Boolean = true) {
        val current = discovery ?: return
        discovery = null
        WeshNexusBle.resume(RADAR)
        current.deadline?.let { main.removeCallbacks(it) }
        current.pruneTask?.let { main.removeCallbacks(it) }
        if (current.scanning) bestEffort { current.scanner.stopScan(current.scanCallback) }
        if (Build.VERSION.SDK_INT >= 26) current.extendedCallback?.let { callback ->
            bestEffort { current.advertiser?.stopAdvertisingSet(callback) }
        }
        val probe = current.probe
        if (probe?.hasActiveStream == true && WeshBleTransport.state != null) {
            retainedProbe = probe
        } else {
            probe?.close()
        }
        bestEffort { current.advertiser?.stopAdvertising(current.advertiseCallback) }
        if (notify) {
            emitPeers(emptyList())
            notifyListeners("discoveryStateChanged", JSObject().put("active", false))
        }
    }

    private fun bestEffort(operation: () -> Unit) {
        try {
            operation()
        } catch (_: RuntimeException) {
            // Permissions, radio availability and callback registrations may change during shutdown.
        }
    }

    private fun setDeadline(current: Discovery, delay: Long, action: () -> Unit) {
        current.deadline?.let { main.removeCallbacks(it) }
        val task = Runnable { if (discovery === current) action() }
        current.deadline = task
        main.postDelayed(task, delay)
    }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else main.post { action() }
    }

    override fun handleOnStart() = onMain {
        foreground = true
        WeshNexus.uiForeground = true
    }

    override fun handleOnStop() = onMain {
        foreground = false
        WeshNexus.uiForeground = false
        rejectStart("CANCELLED", "WESH pasó a segundo plano.")
        leave()
        finishDiscovery()
    }

    override fun handleOnDestroy() = onMain {
        foreground = false
        WeshNexus.uiForeground = false
        rejectStart("CANCELLED", "La actividad se cerró.")
        leave()
        finishDiscovery(notify = false)
        WeshBleTransport.onStateChanged = null
        // Incoming links keep reaching Nexus for the Always On service; it ignores them when idle.
        if (!alwaysOnHolds()) WeshBleTransport.onLink = null
        WeshNexus.bleConnector = null
    }
}
