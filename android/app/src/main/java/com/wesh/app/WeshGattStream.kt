package com.wesh.app

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.ArrayDeque
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** GATT writes with response and indications provide ordered, acknowledged fragments sized to the negotiated MTU. */
internal class WeshGattStream(private val send: (ByteArray) -> Boolean, private val closePeer: () -> Unit) {
    private val monitor = Object()
    private val inbound = ArrayDeque<ByteArray>()
    private var offset = 0
    private var queuedBytes = 0
    private var closed = false
    private val pending = AtomicReference<CompletableFuture<Boolean>?>(null)
    private val writeLock = Any()
    private var link: WeshBleTransport.Link? = null
    @Volatile private var fragment = WeshRangePolicy.MIN_FRAGMENT

    /** Uses MTU - 3 bytes per fragment once both sides agreed on the ATT MTU. */
    fun useMtu(mtu: Int) { fragment = WeshRangePolicy.fragment(mtu) }

    fun asLink(owner: Boolean): WeshBleTransport.Link =
        WeshBleTransport.Link(input, output, owner, "gatt") { shutdown() }.also { link = it }

    fun feed(fragment: ByteArray): Boolean = synchronized(monitor) {
        if (closed || fragment.isEmpty() || fragment.size > WeshRangePolicy.MAX_FRAGMENT || queuedBytes + fragment.size > 64 * 1024) {
            return@synchronized false
        }
        inbound.add(fragment.copyOf())
        queuedBytes += fragment.size
        monitor.notifyAll()
        true
    }

    fun acknowledge(success: Boolean) {
        pending.getAndSet(null)?.complete(success)
    }

    fun abort() {
        link?.close() ?: shutdown()
    }

    private fun shutdown() {
        synchronized(monitor) {
            if (closed) return
            closed = true
            inbound.clear()
            queuedBytes = 0
            monitor.notifyAll()
        }
        pending.getAndSet(null)?.complete(false)
        runCatching { closePeer() }
    }

    private val input = object : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
        }

        override fun read(buffer: ByteArray, start: Int, length: Int): Int {
            if (length == 0) return 0
            if (start < 0 || length < 0 || length > buffer.size - start) throw IndexOutOfBoundsException()
            synchronized(monitor) {
                while (!closed && inbound.isEmpty()) {
                    try {
                        monitor.wait()
                    } catch (error: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw IOException("Lectura GATT interrumpida.", error)
                    }
                }
                if (closed) return -1
                var copied = 0
                while (copied < length && inbound.isNotEmpty()) {
                    val current = inbound.first
                    val count = minOf(length - copied, current.size - offset)
                    current.copyInto(buffer, start + copied, offset, offset + count)
                    offset += count
                    copied += count
                    queuedBytes -= count
                    if (offset == current.size) {
                        inbound.removeFirst()
                        offset = 0
                    }
                }
                return copied
            }
        }

        override fun close() = abort()
    }

    private val output = object : OutputStream() {
        override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)

        override fun write(buffer: ByteArray, start: Int, length: Int) {
            if (start < 0 || length < 0 || length > buffer.size - start) throw IndexOutOfBoundsException()
            synchronized(writeLock) {
                var cursor = start
                val end = start + length
                while (cursor < end) {
                    synchronized(monitor) { if (closed) throw IOException("El enlace GATT se cerró.") }
                    val next = minOf(cursor + fragment, end)
                    val confirmation = CompletableFuture<Boolean>()
                    pending.set(confirmation)
                    try {
                        if (!send(buffer.copyOfRange(cursor, next)) ||
                            !confirmation.get(8, TimeUnit.SECONDS)
                        ) throw IOException("No se confirmó el envío GATT.")
                    } catch (error: Exception) {
                        if (error is InterruptedException) Thread.currentThread().interrupt()
                        abort()
                        throw IOException("Error de escritura GATT.", error)
                    } finally {
                        pending.compareAndSet(confirmation, null)
                    }
                    cursor = next
                }
            }
        }

        override fun close() = abort()
    }
}
