package com.wesh.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Build
import java.io.Closeable
import java.util.UUID

/**
 * A bounded link measurement. No chat content or identity information is exposed.
 * All control and state transitions occur on the main looper.
 */
@SuppressLint("MissingPermission")
internal class WeshGattProbe(private val context: Context, private val capabilities: WeshBleCapabilities) : Closeable {
    companion object {
        val SERVICE: UUID = UUID.fromString("ce81dc02-ca0f-4dee-85ca-47ed23508154")
        private val MARKER: UUID = UUID.fromString("ce81dc03-ca0f-4dee-85ca-47ed23508154")
        val PSM: UUID = UUID.fromString("ce81dc04-ca0f-4dee-85ca-47ed23508154")
        val RX: UUID = UUID.fromString("ce81dc05-ca0f-4dee-85ca-47ed23508154")
        val TX: UUID = UUID.fromString("ce81dc06-ca0f-4dee-85ca-47ed23508154")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    data class Measurement(val rssi: Int?, val txPhy: Int?, val rxPhy: Int?, val preference: WeshPhyPreference)
    private val main = Handler(Looper.getMainLooper())
    private var server: BluetoothGattServer? = null
    private var client: BluetoothGatt? = null
    private var serverPeer: BluetoothDevice? = null
    private var completion: ((Result<Measurement>) -> Unit)? = null
    private var ready: ((Boolean) -> Unit)? = null
    private var timeout: Runnable? = null
    private var serverTimeout: Runnable? = null
    private var signal: Int? = null
    private var preference = WeshPhyPreference.ONE_M
    private var phyReadScheduled = false
    private var l2cap: WeshBleTransport.Listener? = null
    private var stream: WeshGattStream? = null
    private var peerMtu = 23
    val hasActiveStream get() = stream != null

    fun open(onReady: (Boolean) -> Unit) {
        ready = onReady
        l2cap = WeshBleTransport.listen(context)
        val callback = object : BluetoothGattServerCallback() {
            override fun onServiceAdded(status: Int, service: BluetoothGattService) {
                main.post { if (service.uuid == SERVICE) completeReady(status == BluetoothGatt.GATT_SUCCESS) }
            }

            override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
                main.post {
                    val current = server ?: return@post
                    if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                        if (serverPeer != null && serverPeer != device) {
                            runCatching { current.cancelConnection(device) }
                            return@post
                        }
                        serverPeer = device
                        peerMtu = 23
                        if (capabilities.coded || capabilities.twoM) runCatching {
                            var supported = BluetoothDevice.PHY_LE_1M_MASK
                            if (capabilities.coded) supported = supported or BluetoothDevice.PHY_LE_CODED_MASK
                            if (capabilities.twoM) supported = supported or BluetoothDevice.PHY_LE_2M_MASK
                            current.setPreferredPhy(device, supported, supported, BluetoothDevice.PHY_OPTION_NO_PREFERRED)
                        }
                        serverTimeout?.let(main::removeCallbacks)
                        serverTimeout = Runnable { runCatching { current.cancelConnection(device) } }
                        main.postDelayed(serverTimeout!!, 15000)
                    } else if (serverPeer == device) {
                        serverTimeout?.let(main::removeCallbacks)
                        stream?.abort()
                        stream = null
                        serverPeer = null
                    }
                }
            }

            override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int,
                offset: Int, characteristic: BluetoothGattCharacteristic) {
                main.post {
                    val psm = l2cap?.psm ?: 0
                    val value = when (characteristic.uuid) {
                        MARKER -> byteArrayOf(1)
                        PSM -> byteArrayOf((psm ushr 8).toByte(), psm.toByte())
                        else -> null
                    }
                    if (characteristic.uuid == PSM && serverPeer == device) {
                        serverTimeout?.let(main::removeCallbacks)
                        serverTimeout = Runnable { runCatching { server?.cancelConnection(device) } }
                        main.postDelayed(serverTimeout!!, 30_000)
                    }
                    runCatching {
                        server?.sendResponse(device, requestId,
                            if (value != null && offset in 0..value.size) BluetoothGatt.GATT_SUCCESS
                            else BluetoothGatt.GATT_FAILURE,
                            offset, if (value != null && offset in 0..value.size)
                                value.copyOfRange(offset, value.size) else null)
                    }
                }
            }

            override fun onDescriptorWriteRequest(device: BluetoothDevice, requestId: Int,
                descriptor: BluetoothGattDescriptor, preparedWrite: Boolean, responseNeeded: Boolean,
                offset: Int, value: ByteArray) {
                val requested = value.copyOf()
                main.post {
                    val current = server ?: return@post
                    val valid = device == serverPeer && descriptor.uuid == CCCD &&
                        descriptor.characteristic.uuid == TX && !preparedWrite && responseNeeded &&
                        offset == 0 && requested.contentEquals(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE) &&
                        stream == null && WeshBleTransport.state == null
                    if (!valid) {
                        if (responseNeeded) runCatching {
                            current.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                        }
                        return@post
                    }
                    val candidate = WeshGattStream(
                        send = { fragment -> notifyFragment(current, device, descriptor.characteristic, fragment) },
                        closePeer = {
                            main.post { runCatching { current.cancelConnection(device) } }
                        }
                    )
                    candidate.useMtu(peerMtu)
                    val link = candidate.asLink(true)
                    stream = candidate
                    serverTimeout?.let(main::removeCallbacks)
                    val response = runCatching {
                        current.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                    }.getOrDefault(false)
                    if (!response || !WeshBleTransport.publish(link)) {
                        candidate.abort()
                        stream = null
                    }
                }
            }

            override fun onCharacteristicWriteRequest(device: BluetoothDevice, requestId: Int,
                characteristic: BluetoothGattCharacteristic, preparedWrite: Boolean, responseNeeded: Boolean,
                offset: Int, value: ByteArray) {
                val fragment = value.copyOf()
                main.post {
                    val current = server ?: return@post
                    val active = stream
                    val accepted = device == serverPeer && characteristic.uuid == RX && !preparedWrite &&
                        responseNeeded && offset == 0 && active?.feed(fragment) == true
                    if (responseNeeded) runCatching {
                        current.sendResponse(device, requestId,
                            if (accepted) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, offset, null)
                    }
                    if (!accepted && device == serverPeer) active?.abort()
                }
            }

            override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
                main.post {
                    if (serverPeer != device) return@post
                    peerMtu = mtu
                    stream?.useMtu(mtu)
                }
            }

            override fun onNotificationSent(device: BluetoothDevice, status: Int) {
                main.post { if (serverPeer == device) stream?.acknowledge(status == BluetoothGatt.GATT_SUCCESS) }
            }
        }
        try {
            server = context.getSystemService(BluetoothManager::class.java)?.openGattServer(context, callback)
            val service = BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            service.addCharacteristic(BluetoothGattCharacteristic(MARKER,
                BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ))
            service.addCharacteristic(BluetoothGattCharacteristic(PSM,
                BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ))
            service.addCharacteristic(BluetoothGattCharacteristic(RX,
                BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE))
            val tx = BluetoothGattCharacteristic(TX, BluetoothGattCharacteristic.PROPERTY_INDICATE, 0)
            tx.addDescriptor(BluetoothGattDescriptor(CCCD,
                BluetoothGattDescriptor.PERMISSION_WRITE))
            service.addCharacteristic(tx)
            if (server?.addService(service) != true) completeReady(false)
        } catch (_: Exception) {
            completeReady(false)
        }
        if (ready != null) main.postDelayed({ completeReady(false) }, 3000)
    }

    private fun completeReady(success: Boolean) {
        val callback = ready ?: return
        ready = null
        if (!success) {
            runCatching { server?.close() }
            server = null
            l2cap?.close()
            l2cap = null
        }
        callback(success)
    }

    fun measure(device: BluetoothDevice, observedRssi: Int, onComplete: (Result<Measurement>) -> Unit) {
        if (completion != null) {
            onComplete(Result.failure(IllegalStateException("Ya hay una medición activa.")))
            return
        }
        completion = onComplete
        signal = null
        phyReadScheduled = false
        preference = WeshRangePolicy.preferredPhy(capabilities, observedRssi)
        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                main.post {
                    if (client !== gatt) return@post
                    if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                        fail("No se pudo mantener el enlace de prueba.")
                    } else if (newState == BluetoothProfile.STATE_CONNECTED) {
                        if (!runCatching { gatt.discoverServices() }.getOrDefault(false)) fail("No se pudo consultar el servicio.")
                    }
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                main.post {
                    if (client !== gatt) return@post
                    if (status != BluetoothGatt.GATT_SUCCESS || gatt.getService(SERVICE)?.getCharacteristic(MARKER) == null) {
                        fail("El otro dispositivo no ofrece el servicio de medición WESH.")
                        return@post
                    }
                    if (!runCatching { gatt.readRemoteRssi() }.getOrDefault(false)) requestPhy(gatt, observedRssi)
                }
            }

            override fun onReadRemoteRssi(gatt: BluetoothGatt, rssi: Int, status: Int) {
                main.post {
                    if (client !== gatt) return@post
                    if (status == BluetoothGatt.GATT_SUCCESS) signal = rssi
                    requestPhy(gatt, signal ?: observedRssi)
                }
            }

            override fun onPhyUpdate(gatt: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) = Unit

            override fun onPhyRead(gatt: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
                main.post {
                    if (client !== gatt) return@post
                    finish(Result.success(Measurement(signal,
                        txPhy.takeIf { status == BluetoothGatt.GATT_SUCCESS },
                        rxPhy.takeIf { status == BluetoothGatt.GATT_SUCCESS }, preference)))
                }
            }
        }
        try {
            // The connection initially uses the PHY family indicated by the scan strength.
            client = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE, mask(preference))
            if (client == null) {
                fail("Android no abrió el enlace de prueba.")
                return
            }
            timeout = Runnable { fail("Se agotó el tiempo de medición.") }
            main.postDelayed(timeout!!, 15000)
        } catch (_: Exception) {
            fail("Android no pudo abrir el enlace de prueba.")
        }
    }

    private fun requestPhy(gatt: BluetoothGatt, rssi: Int) {
        if (phyReadScheduled) return
        phyReadScheduled = true
        preference = WeshRangePolicy.preferredPhy(capabilities, rssi)
        val mask = mask(preference)
        val option = when (preference) {
            WeshPhyPreference.CODED_S8 -> BluetoothDevice.PHY_OPTION_S8
            WeshPhyPreference.CODED_S2 -> BluetoothDevice.PHY_OPTION_S2
            else -> BluetoothDevice.PHY_OPTION_NO_PREFERRED
        }
        runCatching { gatt.setPreferredPhy(mask, mask, option) }
        main.postDelayed({
            if (client === gatt) {
                runCatching { gatt.readPhy() }.onFailure {
                    finish(Result.success(Measurement(signal, null, null, preference)))
                }
            }
        }, 1200)
    }

    private fun mask(value: WeshPhyPreference) = when (value) {
        WeshPhyPreference.ONE_M -> BluetoothDevice.PHY_LE_1M_MASK
        WeshPhyPreference.TWO_M -> BluetoothDevice.PHY_LE_2M_MASK or BluetoothDevice.PHY_LE_1M_MASK
        else -> BluetoothDevice.PHY_LE_CODED_MASK or BluetoothDevice.PHY_LE_1M_MASK
    }

    private fun fail(message: String) = finish(Result.failure(IllegalStateException(message)))

    private fun notifyFragment(current: BluetoothGattServer, device: BluetoothDevice,
        characteristic: BluetoothGattCharacteristic, fragment: ByteArray): Boolean =
        if (Build.VERSION.SDK_INT >= 33) {
            current.notifyCharacteristicChanged(device, characteristic, true, fragment) ==
                BluetoothStatusCodes.SUCCESS
        } else {
            characteristic.value = fragment
            current.notifyCharacteristicChanged(device, characteristic, true)
        }

    private fun finish(result: Result<Measurement>) {
        val callback = completion ?: return
        completion = null
        timeout?.let(main::removeCallbacks)
        val current = client
        client = null
        runCatching { current?.disconnect() }
        runCatching { current?.close() }
        callback(result)
    }

    override fun close() {
        ready = null
        l2cap?.close()
        l2cap = null
        stream?.abort()
        stream = null
        fail("Medición cancelada.")
        serverTimeout?.let(main::removeCallbacks)
        runCatching { serverPeer?.let { server?.cancelConnection(it) } }
        runCatching { server?.close() }
        server = null
        serverPeer = null
    }
}
