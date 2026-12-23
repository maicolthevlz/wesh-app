package com.wesh.app

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/** Bridges a non-IP duplex transport to the platform SSLSocket without exposing any external port. */
internal class WeshStreamTunnel(
    private val input: InputStream,
    private val output: OutputStream,
    private val transport: Closeable
) : Closeable {
    private val closed = AtomicBoolean()
    val socket: Socket
    private val bridge: Socket

    init {
        val localhost = InetAddress.getByName("127.0.0.1")
        val listener = ServerSocket()
        val endpoint = Socket()
        var accepted: Socket? = null
        try {
            listener.bind(InetSocketAddress(localhost, 0), 1)
            listener.soTimeout = 2000
            endpoint.connect(InetSocketAddress(localhost, listener.localPort), 2000)
            accepted = listener.accept()
            check(accepted.inetAddress == localhost && accepted.port == endpoint.localPort)
            socket = endpoint
            bridge = accepted
        } catch (error: Exception) {
            runCatching { accepted?.close() }
            runCatching { endpoint.close() }
            runCatching { transport.close() }
            throw error
        } finally {
            listener.close()
        }
        forward(input, bridge.getOutputStream(), "radio-in")
        forward(bridge.getInputStream(), output, "radio-out")
    }

    private fun forward(from: InputStream, to: OutputStream, name: String) {
        Thread({
            try {
                val buffer = ByteArray(4096)
                while (!closed.get()) {
                    val count = from.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    to.write(buffer, 0, count)
                    to.flush()
                }
            } catch (_: Exception) {
                // Closing either half ends the authenticated session.
            } finally {
                close()
            }
        }, "wesh-$name").apply { isDaemon = true; start() }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { socket.close() }
        runCatching { bridge.close() }
        runCatching { transport.close() }
    }
}
