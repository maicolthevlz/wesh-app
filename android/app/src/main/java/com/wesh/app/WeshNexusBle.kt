package com.wesh.app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import com.wesh.app.nexus.BleDutyCycle
import com.wesh.app.nexus.NexusAvailability
import com.wesh.app.nexus.NexusSighting
import com.wesh.app.nexus.NexusTransport
import com.wesh.app.nexus.PresenceBeacon

/**
 * Background Bluetooth for Always On 2.0 (WESH NEXT Block B).
 *
 * While the Always On service runs, this keeps the phone findable by its contacts over Bluetooth
 * with WESH closed: a low-power connectable advertisement carrying only the rotating presence
 * beacon, a GATT server ([WeshGattProbe]) that accepts their links, and a duty-cycled filtered
 * scan ([BleDutyCycle]) that reports beacons to [WeshNexus]. It also opens outgoing links for the
 * Nexus planner when the Radar screen is not the one holding Bluetooth.
 *
 * The Radar screen's own discovery ([WeshBluetoothPlugin]) is louder and shorter. While it runs,
 * this radio steps aside ([yield]) so the phone never has two GATT servers with the same service.
 *
 * Only Android 12 and later: there BLUETOOTH_SCAN is granted without location, so scanning from
 * a connected-device foreground service is allowed. On Android 10 and 11 background scanning
 * would need background location, which WESH does not ask for, so Always On stays on Wi-Fi there.
 */
internal class WeshNexusBle private constructor(private val context: Context) {
    companion object {
        private val DISCOVERY_SERVICE = ParcelUuid.fromString("1ac41963-45b3-4435-a9b8-c2bc079503ef")
        private const val TICK_MS = 2_000L
        private const val CONNECT_TIMEOUT_MS = 25_000L

        private var shared: WeshNexusBle? = null
        private val owners = HashSet<String>()
        private val yielders = HashSet<String>()

        /** True on Android versions where WESH may scan Bluetooth with the app closed. */
        val supported: Boolean get() = Build.VERSION.SDK_INT >= 31

        @Synchronized
        fun acquire(context: Context, owner: String) {
            if (!supported) return
            val radio = shared ?: WeshNexusBle(context.applicationContext).also { shared = it }
            if (owners.add(owner) && owners.size == 1) radio.start()
        }

        @Synchronized
        fun release(owner: String) {
            if (owners.remove(owner) && owners.isEmpty()) shared?.stop()
        }

        /** The Radar screen takes Bluetooth for its own discovery; this radio pauses until [resume]. */
        @Synchronized
        fun yield(by: String) {
            if (yielders.add(by)) shared?.now { it.pause() }
        }

        @Synchronized
        fun resume(by: String) {
            if (yielders.remove(by) && yielders.isEmpty()) shared?.now { it.unpause() }
        }

        @Synchronized
        private fun yielded(): Boolean = yielders.isNotEmpty()

        /** A contact has queued messages: scan more often until they flow. */
        @Volatile var urgent = false

        /** Opens an outgoing link from the background, or null when this radio is not running. */
        val connector: WeshNexus.BleConnector?
            @Synchronized get() = shared?.takeIf { it.running }?.let { radio ->
                WeshNexus.BleConnector { endpoint, done -> radio.post { it.connect(endpoint, done) } }
            }

        /** A Radar probe that still carries a live link when the screen closes: keep it until that link ends. */
        @Synchronized
        fun adopt(probe: WeshGattProbe): Boolean {
            val radio = shared?.takeIf { it.running } ?: return false
            radio.post { it.keep(probe) }
            return true
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val cycle = BleDutyCycle(System::currentTimeMillis)
    @Volatile private var running = false
    private var paused = false
    private var adapter: BluetoothAdapter? = null
    private var probe: WeshGattProbe? = null
    private var probeReady = false
    private var coded: AdvertisingSetCallback? = null
    private var codedBeacon: String? = null
    private var capabilities: WeshBleCapabilities? = null
    private var adopted: WeshGattProbe? = null
    private var advertising: AdvertiseCallback? = null
    private var advertisedBeacon: String? = null
    private var scan: ScanCallback? = null
    private var connecting: WeshGattConnection? = null

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            runCatching { reconcile() }
            main.postDelayed(this, TICK_MS)
        }
    }

    private fun post(action: (WeshNexusBle) -> Unit) = main.post { action(this) }

    /** Runs inline on the main thread, so the Radar's own server starts only after this one stopped. */
    private fun now(action: (WeshNexusBle) -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action(this) else post(action)
    }

    private fun start() = main.post {
        if (running) return@post
        running = true
        paused = yielded()
        WeshBleTransport.onLink = { link -> WeshNexus.incoming(link) }
        cycle.reset()
        main.post(tick)
    }

    private fun stop() = main.post {
        if (!running) return@post
        running = false
        main.removeCallbacks(tick)
        silence(keepLinks = false)
        adopted?.close()
        adopted = null
        if (!paused) WeshNexus.setAvailability(NexusTransport.BLE_GATT, NexusAvailability.PAUSED)
    }

    private fun pause() {
        if (!running || paused) return
        paused = true
        silence(keepLinks = true)
    }

    private fun unpause() {
        if (!running || !paused) return
        paused = false
        cycle.reset()
    }

    private fun granted(): Boolean = listOf(
        Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT
    ).all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    /** One radio step: keep the server and advertisement up, and follow the scan rhythm. */
    @SuppressLint("MissingPermission")
    private fun reconcile() {
        if (adopted != null && WeshBleTransport.state == null) {
            adopted?.close()
            adopted = null
        }
        if (paused) return
        if (!granted()) {
            silence(keepLinks = true)
            WeshNexus.setAvailability(NexusTransport.BLE_GATT, NexusAvailability.NO_PERMISSION)
            return
        }
        val current = context.getSystemService(BluetoothManager::class.java)?.adapter
        if (current == null || !current.isEnabled) {
            silence(keepLinks = false)
            WeshNexus.setAvailability(NexusTransport.BLE_GATT,
                if (current == null) NexusAvailability.UNSUPPORTED else NexusAvailability.RADIO_OFF)
            return
        }
        adapter = current
        WeshNexus.setAvailability(NexusTransport.BLE_GATT, NexusAvailability.AVAILABLE)
        if (capabilities == null) capabilities = WeshGattConnection.capabilities(context)
        if (probe == null) openServer()
        // WESH Power Engine: saver rhythms, a faster rhythm for Maximum or Station, and with WESH
        // Zero no scanning at all unless a message is waiting.
        val power = WeshPower.plan(context)
        val saving = power.saver
        advertise()
        advertiseCoded(!saving)
        if (!power.idleScan && !urgent) { cycle.reset(); stopScan() }
        else if (cycle.tick(saving, urgent || power.eager)) startScan() else stopScan()
    }

    private fun openServer() {
        val server = WeshGattProbe(context, WeshGattConnection.capabilities(context))
        probe = server
        probeReady = false
        server.open { ready ->
            main.post {
                if (probe !== server) return@post
                probeReady = ready
                // Re-advertise as connectable now that the server can accept links.
                advertisedBeacon = null
            }
        }
    }

    /** Low-power advertisement with the beacon; refreshed when the beacon rotates or the server comes up. */
    @SuppressLint("MissingPermission")
    private fun advertise() {
        val beacon = WeshNexus.localAdvert() ?: return
        val key = beacon.id + probeReady
        if (key == advertisedBeacon && advertising != null) return
        val advertiser = adapter?.bluetoothLeAdvertiser ?: return
        advertising?.let { old -> runCatching { advertiser.stopAdvertising(old) } }
        val callback = object : AdvertiseCallback() {
            override fun onStartFailure(errorCode: Int) {
                main.post { if (advertising === this) { advertising = null; advertisedBeacon = null } }
            }
        }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(probeReady)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder().addServiceUuid(DISCOVERY_SERVICE)
            .setIncludeDeviceName(false).setIncludeTxPowerLevel(false).build()
        val response = AdvertiseData.Builder().setIncludeDeviceName(false).setIncludeTxPowerLevel(false)
            .addServiceData(DISCOVERY_SERVICE, PresenceBeacon.encode(beacon)).build()
        advertising = callback
        advertisedBeacon = key
        runCatching { advertiser.startAdvertising(settings, data, response, callback) }.onFailure {
            advertising = null
            advertisedBeacon = null
        }
    }

    @SuppressLint("MissingPermission")
    /**
     * Long Range: where the controller supports LE Coded, a second, sparse extended advertisement on the
     * Coded PHY carries the same rotating beacon, so contacts can find the phone farther away. It stops
     * with battery saver on.
     */
    private fun advertiseCoded(allowed: Boolean) {
        val beacon = WeshNexus.localAdvert()
        val caps = capabilities
        if (!allowed || beacon == null || caps == null || !caps.coded || !caps.extended) {
            stopCoded()
            return
        }
        val key = beacon.id + probeReady
        if (key == codedBeacon && coded != null) return
        stopCoded()
        val advertiser = adapter?.bluetoothLeAdvertiser ?: return
        val callback = object : AdvertisingSetCallback() {
            override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) {
                main.post {
                    if (coded === this && status != ADVERTISE_SUCCESS) { coded = null; codedBeacon = null }
                }
            }
        }
        val params = AdvertisingSetParameters.Builder().setLegacyMode(false)
            .setConnectable(probeReady).setScannable(false)
            .setPrimaryPhy(BluetoothDevice.PHY_LE_CODED).setSecondaryPhy(BluetoothDevice.PHY_LE_CODED)
            .setInterval(AdvertisingSetParameters.INTERVAL_HIGH)
            .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_MEDIUM).build()
        val data = AdvertiseData.Builder().addServiceUuid(DISCOVERY_SERVICE)
            .setIncludeDeviceName(false).setIncludeTxPowerLevel(false)
            .addServiceData(DISCOVERY_SERVICE, PresenceBeacon.encode(beacon)).build()
        coded = callback
        codedBeacon = key
        runCatching { advertiser.startAdvertisingSet(params, data, null, null, null, callback) }.onFailure {
            coded = null
            codedBeacon = null
        }
    }

    private fun stopCoded() {
        coded?.let { callback -> runCatching { adapter?.bluetoothLeAdvertiser?.stopAdvertisingSet(callback) } }
        coded = null
        codedBeacon = null
    }

    private fun startScan() {
        if (scan != null) return
        val scanner = adapter?.bluetoothLeScanner ?: return cycle.interrupted()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                main.post { if (scan === this) receive(result) }
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                main.post { if (scan === this) results.forEach(::receive) }
            }

            override fun onScanFailed(errorCode: Int) {
                main.post {
                    if (scan !== this) return@post
                    scan = null
                    cycle.interrupted()
                }
            }
        }
        // A filtered scan keeps running with the screen off; unfiltered ones are paused by Android.
        val filter = ScanFilter.Builder().setServiceUuid(DISCOVERY_SERVICE).build()
        val builder = ScanSettings.Builder()
            .setScanMode(if (urgent) ScanSettings.SCAN_MODE_BALANCED else ScanSettings.SCAN_MODE_LOW_POWER)
        val caps = capabilities
        // Also hear Coded (long range) advertisements where the controller can.
        if (caps != null && caps.extended && caps.coded) builder.setLegacy(false).setPhy(ScanSettings.PHY_LE_ALL_SUPPORTED)
        val settings = builder.build()
        scan = callback
        runCatching { scanner.startScan(listOf(filter), settings, callback) }.onFailure {
            scan = null
            cycle.interrupted()
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        val callback = scan ?: return
        scan = null
        runCatching { adapter?.bluetoothLeScanner?.stopScan(callback) }
        WeshNexus.prune()
    }

    private fun receive(result: ScanResult) {
        val beacon = PresenceBeacon.decode(result.scanRecord?.getServiceData(DISCOVERY_SERVICE)) ?: return
        WeshNexus.observe(NexusSighting(NexusTransport.BLE_GATT, result.device.address, beacon,
            System.currentTimeMillis(), result.rssi, result.isConnectable))
    }

    /** Outgoing link for the Nexus planner. One at a time, and never over a live link. */
    @SuppressLint("MissingPermission")
    private fun connect(endpoint: String, done: (Result<WeshBleTransport.Link>) -> Unit) {
        val failure = { message: String -> done(Result.failure(IllegalStateException(message))) }
        if (!running || paused) return failure("Bluetooth no está listo.")
        if (connecting != null || WeshBleTransport.state != null) return failure("Ya hay un enlace Bluetooth en curso.")
        if (!granted()) return failure("Falta el permiso Bluetooth.")
        val device = runCatching { adapter?.getRemoteDevice(endpoint) }.getOrNull()
            ?: return failure("Ese contacto ya no está cerca.")
        // Scanning while a link is being set up slows it down on many radios.
        stopScan()
        cycle.interrupted()
        val candidate = WeshGattConnection(context, device, false)
        connecting = candidate
        val timeout = Runnable {
            if (connecting === candidate) {
                connecting = null
                candidate.close()
                failure("No se pudo conectar por Bluetooth.")
            }
        }
        main.postDelayed(timeout, CONNECT_TIMEOUT_MS)
        candidate.open { result ->
            main.post {
                main.removeCallbacks(timeout)
                if (connecting !== candidate) {
                    result.getOrNull()?.close()
                    return@post
                }
                connecting = null
                result.fold({ link ->
                    if (WeshBleTransport.publish(link)) done(Result.success(link))
                    else {
                        link.close()
                        failure("Ya hay otro enlace activo.")
                    }
                }, { error -> done(Result.failure(error)) })
            }
        }
    }

    private fun keep(server: WeshGattProbe) {
        adopted?.takeIf { it !== server }?.close()
        adopted = server
    }

    /** Stops advertising and scanning. With [keepLinks], a live link and its server stay up. */
    @SuppressLint("MissingPermission")
    private fun silence(keepLinks: Boolean) {
        stopScan()
        advertising?.let { callback -> runCatching { adapter?.bluetoothLeAdvertiser?.stopAdvertising(callback) } }
        advertising = null
        advertisedBeacon = null
        stopCoded()
        val pending = connecting
        connecting = null
        pending?.close()
        val server = probe
        probe = null
        probeReady = false
        if (server != null) {
            if (keepLinks && server.hasActiveStream && WeshBleTransport.state != null) keep(server)
            else server.close()
        }
    }
}
