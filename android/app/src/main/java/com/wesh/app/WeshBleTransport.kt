package com.wesh.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.Build
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** One foreground byte-stream session. TLS and delivery receipts are handled by WESH above it. */
internal object WeshBleTransport {
    class Link(
        val input: InputStream,
        val output: OutputStream,
        val owner: Boolean,
        val kind: String,
        private val closeTransport: () -> Unit
    ) : Closeable {
        private val closed = AtomicBoolean(false)
        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            try {
                runCatching { closeTransport() }
            } finally {
                lost(this)
            }
        }
    }

    @Volatile var state: Link? = null
        private set
    @Volatile var onLink: ((Link) -> Unit)? = null
    @Volatile var onStateChanged: ((Link?) -> Unit)? = null

    fun publish(link: Link): Boolean {
        synchronized(this) {
            if (state != null) return false
            state = link
        }
        runCatching { onStateChanged?.invoke(link) }
        if (state === link) runCatching { onLink?.invoke(link) }
        return true
    }

    private fun lost(link: Link) {
        synchronized(this) {
            if (state !== link) return
            state = null
        }
        runCatching { onStateChanged?.invoke(null) }
    }

    fun disconnect() {
        state?.close()
    }

    @SuppressLint("MissingPermission", "NewApi")
    fun listen(context: Context): Listener? {
        if (Build.VERSION.SDK_INT < 29) return null
        val socket = runCatching {
            context.getSystemService(BluetoothManager::class.java)?.adapter?.listenUsingL2capChannel()
        }.getOrNull() ?: return null
        return Listener(socket)
    }

    @SuppressLint("MissingPermission", "NewApi")
    fun connect(device: BluetoothDevice, psm: Int, timeoutMs: Long = 20_000L): Link? {
        if (Build.VERSION.SDK_INT < 29 || psm !in 128..255 || state != null) return null
        val socket = runCatching { device.createL2capChannel(psm) }.getOrNull() ?: return null
        val done = AtomicBoolean(false)
        val watchdog = thread(isDaemon = true, name = "WESH-L2CAP-connect-timeout") {
            try {
                Thread.sleep(timeoutMs)
                if (!done.get()) runCatching { socket.close() }
            } catch (_: InterruptedException) {
                // Connection or cancellation completed.
            }
        }
        return try {
            socket.connect()
            socketLink(socket, false)
        } catch (_: Exception) {
            runCatching { socket.close() }
            null
        } finally {
            done.set(true)
            watchdog.interrupt()
        }
    }

    @SuppressLint("MissingPermission", "NewApi")
    internal class Listener(private val socket: BluetoothServerSocket) : Closeable {
        val psm: Int = socket.psm
        private val closed = AtomicBoolean(false)

        init {
            thread(isDaemon = true, name = "WESH-L2CAP-listen") {
                while (!closed.get()) {
                    val client = runCatching { socket.accept() }.getOrNull() ?: break
                    val link = runCatching { socketLink(client, true) }.getOrNull()
                    if (link == null) {
                        runCatching { client.close() }
                    } else if (closed.get() || !publish(link)) {
                        link.close()
                    }
                }
            }
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) runCatching { socket.close() }
        }
    }

    private fun socketLink(socket: BluetoothSocket, owner: Boolean) =
        Link(socket.inputStream, socket.outputStream, owner, "l2cap") { socket.close() }
}
