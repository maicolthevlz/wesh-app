package com.wesh.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.Closeable
import kotlin.concurrent.thread

/** Foreground BLE negotiation. Read the dynamic CoC PSM, otherwise use reliable GATT. */
@SuppressLint("MissingPermission", "NewApi")
internal class WeshGattConnection(
    private val context: Context,
    private val device: BluetoothDevice,
    private val forceGatt: Boolean
): Closeable {
    private val main = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private var stream: WeshGattStream? = null
    private var link: WeshBleTransport.Link? = null
    private var completion: ((Result<WeshBleTransport.Link>) -> Unit)? = null
    private var deadline: Runnable? = null
    private var closed = false
    private var negotiating = false
    private val capabilities = capabilities(context)
    private var mtu = 23
    private var discovering = false
    private var phy: WeshPhyAdapter? = null
    private var tuning: Runnable? = null

    fun open(onComplete: (Result<WeshBleTransport.Link>) -> Unit) {
        completion = onComplete
        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(current: BluetoothGatt, status: Int, newState: Int) {
                main.post {
                    if (gatt !== current) return@post
                    if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                        fail("El enlace GATT se cerró.")
                    } else if (newState == BluetoothProfile.STATE_CONNECTED && !discovering) {
                        // Larger fragments first: 512 bytes per write instead of 20 when both sides agree.
                        if (runCatching { current.requestMtu(WeshRangePolicy.REQUESTED_MTU) }.getOrDefault(false)) {
                            main.postDelayed({ if (gatt === current && !discovering) discover(current) }, 3_000)
                        } else discover(current)
                    }
                }
            }

            override fun onMtuChanged(current: BluetoothGatt, value: Int, status: Int) {
                main.post {
                    if (gatt !== current) return@post
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        mtu = value
                        stream?.useMtu(value)
                    }
                    if (!discovering) discover(current)
                }
            }

            override fun onReadRemoteRssi(current: BluetoothGatt, rssi: Int, status: Int) {
                main.post {
                    if (gatt !== current || status != BluetoothGatt.GATT_SUCCESS) return@post
                    phy?.sample(rssi, SystemClock.elapsedRealtime())?.let { request(current, it) }
                }
            }

            override fun onServicesDiscovered(current: BluetoothGatt, status: Int) {
                main.post {
                    if (gatt !== current) return@post
                    val service = current.getService(WeshGattProbe.SERVICE)
                    if (status != BluetoothGatt.GATT_SUCCESS || service == null) {
                        fail("El otro dispositivo no ofrece el servicio WESH.")
                        return@post
                    }
                    val psm = service.getCharacteristic(WeshGattProbe.PSM)
                    if (!forceGatt && Build.VERSION.SDK_INT >= 29 && psm != null &&
                        runCatching { current.readCharacteristic(psm) }.getOrDefault(false)
                    ) return@post
                    beginGatt(current)
                }
            }

            @Deprecated("Used before Android 13")
            override fun onCharacteristicRead(current: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                val value = characteristic.value?.copyOf() ?: ByteArray(0)
                if (Build.VERSION.SDK_INT < 33) readPsm(current, characteristic, value, status)
            }

            override fun onCharacteristicRead(current: BluetoothGatt, characteristic: BluetoothGattCharacteristic,
                value: ByteArray, status: Int) = readPsm(current, characteristic, value.copyOf(), status)

            override fun onDescriptorWrite(current: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                main.post {
                    if (gatt !== current || descriptor.uuid != WeshGattProbe.CCCD || completion == null) return@post
                    val candidate = link
                    if (status != BluetoothGatt.GATT_SUCCESS || candidate == null) {
                        fail("El dispositivo rechazó las indicaciones GATT.")
                    } else finish(candidate)
                }
            }

            override fun onCharacteristicWrite(current: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                main.post {
                    if (gatt === current && characteristic.uuid == WeshGattProbe.RX) {
                        stream?.acknowledge(status == BluetoothGatt.GATT_SUCCESS)
                    }
                }
            }

            @Deprecated("Used before Android 13")
            override fun onCharacteristicChanged(current: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                val value = characteristic.value?.copyOf() ?: ByteArray(0)
                if (Build.VERSION.SDK_INT < 33) received(current, characteristic, value)
            }

            override fun onCharacteristicChanged(current: BluetoothGatt, characteristic: BluetoothGattCharacteristic,
                value: ByteArray) = received(current, characteristic, value.copyOf())
        }
        try {
            gatt = if (Build.VERSION.SDK_INT >= 26) {
                var phys = BluetoothDevice.PHY_LE_1M_MASK
                if (capabilities.coded) phys = phys or BluetoothDevice.PHY_LE_CODED_MASK
                if (capabilities.twoM) phys = phys or BluetoothDevice.PHY_LE_2M_MASK
                device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE, phys)
            } else device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            if (gatt == null) {
                fail("Android no abrió el enlace GATT.")
                return
            }
            val expiry = Runnable { fail("Se agotó el tiempo de negociación Bluetooth.") }
            deadline = expiry
            main.postDelayed(expiry, 45_000)
        } catch (_: RuntimeException) {
            fail("Android rechazó conectar por Bluetooth.")
        }
    }

    private fun discover(current: BluetoothGatt) {
        discovering = true
        if (!runCatching { current.discoverServices() }.getOrDefault(false)) {
            fail("Android rechazó consultar el servicio WESH.")
        }
    }

    /** Keeps a GATT chat link on the best PHY for its measured signal. L2CAP links leave it to Android. */
    private fun tune(current: BluetoothGatt) {
        if (Build.VERSION.SDK_INT < 26 || !(capabilities.coded || capabilities.twoM)) return
        phy = WeshPhyAdapter(capabilities)
        val tick = object : Runnable {
            override fun run() {
                if (gatt !== current || closed) return
                runCatching { current.readRemoteRssi() }
                main.postDelayed(this, TUNING_MS)
            }
        }
        tuning = tick
        main.post(tick)
    }

    private fun request(current: BluetoothGatt, preference: WeshPhyPreference) {
        val mask = when (preference) {
            WeshPhyPreference.ONE_M -> BluetoothDevice.PHY_LE_1M_MASK
            WeshPhyPreference.TWO_M -> BluetoothDevice.PHY_LE_2M_MASK or BluetoothDevice.PHY_LE_1M_MASK
            else -> BluetoothDevice.PHY_LE_CODED_MASK or BluetoothDevice.PHY_LE_1M_MASK
        }
        val option = when (preference) {
            WeshPhyPreference.CODED_S8 -> BluetoothDevice.PHY_OPTION_S8
            WeshPhyPreference.CODED_S2 -> BluetoothDevice.PHY_OPTION_S2
            else -> BluetoothDevice.PHY_OPTION_NO_PREFERRED
        }
        runCatching { current.setPreferredPhy(mask, mask, option) }
    }

    private fun received(current: BluetoothGatt, characteristic: BluetoothGattCharacteristic, fragment: ByteArray) {
        main.post {
            if (gatt !== current || characteristic.uuid != WeshGattProbe.TX) return@post
            if (stream?.feed(fragment) != true) fail("No se pudo recibir la indicación GATT.")
        }
    }

    private fun readPsm(current: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
        main.post {
            if (gatt !== current || completion == null || negotiating || characteristic.uuid != WeshGattProbe.PSM) return@post
            val psm = if (status == BluetoothGatt.GATT_SUCCESS && value.size == 2) {
                ((value[0].toInt() and 255) shl 8) or (value[1].toInt() and 255)
            } else 0
            if (psm == 0) {
                beginGatt(current)
                return@post
            }
            negotiating = true
            thread(isDaemon = true, name = "WESH-L2CAP-connect") {
                val socketLink = WeshBleTransport.connect(device, psm)
                main.post {
                    negotiating = false
                    if (gatt !== current || completion == null || closed) {
                        socketLink?.close()
                    } else if (socketLink != null) {
                        closeGatt()
                        finish(socketLink)
                    } else {
                        beginGatt(current)
                    }
                }
            }
        }
    }

    private fun beginGatt(current: BluetoothGatt) {
        val service = current.getService(WeshGattProbe.SERVICE)
        val rx = service?.getCharacteristic(WeshGattProbe.RX)
        val tx = service?.getCharacteristic(WeshGattProbe.TX)
        val subscription = tx?.getDescriptor(WeshGattProbe.CCCD)
        if (rx == null || tx == null || subscription == null) {
            fail("El otro dispositivo no ofrece el transporte GATT.")
            return
        }
        val candidate = WeshGattStream(
            send = { fragment ->
                if (Build.VERSION.SDK_INT >= 33) {
                    current.writeCharacteristic(rx, fragment, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                        BluetoothStatusCodes.SUCCESS
                } else {
                    rx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    rx.value = fragment
                    current.writeCharacteristic(rx)
                }
            },
            closePeer = { main.post { closeGatt() } }
        )
        candidate.useMtu(mtu)
        stream = candidate
        link = candidate.asLink(false)
        val subscribed = runCatching {
            if (!current.setCharacteristicNotification(tx, true)) false
            else if (Build.VERSION.SDK_INT >= 33) {
                current.writeDescriptor(subscription, BluetoothGattDescriptor.ENABLE_INDICATION_VALUE) ==
                    BluetoothStatusCodes.SUCCESS
            } else {
                subscription.value = BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                current.writeDescriptor(subscription)
            }
        }.getOrDefault(false)
        if (!subscribed) fail("Android rechazó suscribirse a indicaciones GATT.")
    }

    private fun finish(value: WeshBleTransport.Link) {
        val callback = completion ?: return
        completion = null
        deadline?.let(main::removeCallbacks)
        if (value.kind == "gatt") gatt?.let(::tune)
        callback(Result.success(value))
    }

    private fun fail(message: String) {
        val callback = completion
        completion = null
        close()
        callback?.invoke(Result.failure(IllegalStateException(message)))
    }

    private fun closeGatt() {
        val current = gatt
        gatt = null
        runCatching { current?.disconnect() }
        runCatching { current?.close() }
    }

    override fun close() {
        if (closed) return
        closed = true
        val callback = completion
        completion = null
        deadline?.let(main::removeCallbacks)
        tuning?.let(main::removeCallbacks)
        tuning = null
        stream?.abort()
        stream = null
        closeGatt()
        callback?.invoke(Result.failure(IllegalStateException("Se canceló el enlace Bluetooth.")))
    }

    companion object {
        private const val TUNING_MS = 10_000L

        fun capabilities(context: Context): WeshBleCapabilities {
            if (Build.VERSION.SDK_INT < 26) return WeshBleCapabilities(false, false, false)
            val adapter = context.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
                ?: return WeshBleCapabilities(false, false, false)
            return runCatching {
                WeshBleCapabilities(adapter.isLeCodedPhySupported, adapter.isLe2MPhySupported,
                    adapter.isLeExtendedAdvertisingSupported)
            }.getOrDefault(WeshBleCapabilities(false, false, false))
        }
    }
}
