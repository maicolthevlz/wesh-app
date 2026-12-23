package com.wesh.app

import java.io.DataInputStream
import java.io.DataOutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.SocketException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.security.auth.x500.X500Principal
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WeshTlsTest {
    private val alice = device()
    private val bob = device()
    private val eve = device()
    private val localAddress = "127.0.0.1"
    private val local = InetAddress.getByName(localAddress)

    @Test
    fun mutualTlsExchangesDataAndReturnsPinnedIdentityKeys() {
        val serverTls = WeshTls(bob.fingerprint, alice.transport)
        val clientTls = WeshTls(alice.fingerprint, bob.transport)
        val snapshot = WeshZoneSnapshot("Zona del laboratorio", "Nota compartida")
        val message = WeshPacket.Message("ed06bd95-8aa2-4b65-bd64-9db00483d609", WeshZoneShare.encode(snapshot))
        val worker = Executors.newSingleThreadExecutor()
        try {
            serverTls.listen(0, local).use { server ->
                val exchange = worker.submit {
                    serverTls.accept(server).use { socket ->
                        socket.soTimeout = 5000
                        assertEquals("TLSv1.3", socket.session.protocol)
                        assertArrayEquals(bob.identityPublicKey, serverTls.peerPublicKey(socket))
                        val received = WeshWire.read(DataInputStream(socket.inputStream)) as WeshPacket.Message
                        assertEquals(message, received)
                        assertEquals(snapshot, WeshZoneShare.decode(received.body))
                        WeshWire.write(DataOutputStream(socket.outputStream), WeshPacket.Receipt(message.id))
                    }
                }
                clientTls.connect(localAddress, server.localPort).use { socket ->
                    socket.soTimeout = 5000
                    assertEquals("TLSv1.3", socket.session.protocol)
                    assertArrayEquals(alice.identityPublicKey, clientTls.peerPublicKey(socket))
                    WeshWire.write(DataOutputStream(socket.outputStream), message)
                    assertEquals(WeshPacket.Receipt(message.id), WeshWire.read(DataInputStream(socket.inputStream)))
                }
                exchange.get(10, TimeUnit.SECONDS)
            }
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun tlsRunsOverNonIpDuplexStreams() {
        val aIn = java.io.PipedInputStream(65536)
        val bIn = java.io.PipedInputStream(65536)
        val aOut = java.io.PipedOutputStream(bIn)
        val bOut = java.io.PipedOutputStream(aIn)
        val a = WeshStreamTunnel(aIn, aOut, java.io.Closeable { aIn.close(); aOut.close() })
        val b = WeshStreamTunnel(bIn, bOut, java.io.Closeable { bIn.close(); bOut.close() })
        val worker = Executors.newSingleThreadExecutor()
        try {
            val server = worker.submit {
                WeshTls(bob.fingerprint, alice.transport).overSocket(a.socket, false).use {
                    it.soTimeout = 5000
                    assertEquals("wesh/2", it.applicationProtocol)
                    assertEquals(WeshPacket.Heartbeat, WeshWire.read(DataInputStream(it.inputStream)))
                    WeshWire.write(DataOutputStream(it.outputStream), WeshPacket.Receipt("ed06bd95-8aa2-4b65-bd64-9db00483d609"))
                    // Wait for remote receipt acknowledgement before closing transport.
                    assertEquals(WeshPacket.Heartbeat, WeshWire.read(DataInputStream(it.inputStream)))
                }
            }
            WeshTls(alice.fingerprint, bob.transport).overSocket(b.socket, true).use {
                it.soTimeout = 5000
                assertEquals("wesh/2", it.applicationProtocol)
                WeshWire.write(DataOutputStream(it.outputStream), WeshPacket.Heartbeat)
                assertEquals(WeshPacket.Receipt("ed06bd95-8aa2-4b65-bd64-9db00483d609"), WeshWire.read(DataInputStream(it.inputStream)))
                WeshWire.write(DataOutputStream(it.outputStream), WeshPacket.Heartbeat)
                server.get(10, TimeUnit.SECONDS)
            }
        } finally {
            a.close(); b.close(); worker.shutdownNow()
        }
    }

    @Test
    fun rejectsIncorrectClientAndServerPins() {
        assertHandshakeRejected(
            WeshTls(bob.fingerprint, alice.transport), WeshTls(eve.fingerprint, bob.transport)
        )
        assertHandshakeRejected(
            WeshTls(eve.fingerprint, alice.transport), WeshTls(alice.fingerprint, bob.transport)
        )
    }

    @Test
    fun rejectsLeafFromAnUnrelatedSignerEvenWhenPresentedIdentityIsPinned() {
        val forged = KeyStore.PrivateKeyEntry(
            eve.transport.privateKey,
            arrayOf(eve.transport.certificate, bob.transport.certificateChain.last())
        )
        assertHandshakeRejected(WeshTls(bob.fingerprint, alice.transport), WeshTls(alice.fingerprint, forged))
    }

    @Test
    fun introductionAcceptsAnyValidIdentityAndReportsItsFingerprint() {
        val worker = Executors.newSingleThreadExecutor()
        try {
            val serverTls = WeshTls(null, alice.transport)
            val clientTls = WeshTls(null, bob.transport)
            serverTls.listen(0, local).use { server ->
                val accepted = worker.submit<String> {
                    serverTls.accept(server).use { socket ->
                        socket.soTimeout = 5000
                        assertEquals(WeshPacket.Heartbeat, WeshWire.read(DataInputStream(socket.inputStream)))
                        serverTls.peerFingerprint(socket)
                    }
                }
                clientTls.connect(localAddress, server.localPort).use { socket ->
                    assertEquals(alice.fingerprint, clientTls.peerFingerprint(socket))
                    WeshWire.write(DataOutputStream(socket.outputStream), WeshPacket.Heartbeat)
                    assertEquals(bob.fingerprint, accepted.get(10, TimeUnit.SECONDS))
                }
            }
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun pairingOverAnIntroductionShowsTheSameCodeOnBothPhones() {
        val worker = Executors.newSingleThreadExecutor()
        try {
            val serverTls = WeshTls(null, alice.transport)
            serverTls.listen(0, local).use { server ->
                val responder = worker.submit<String> {
                    serverTls.accept(server).use { socket ->
                        socket.soTimeout = 5000
                        val input = DataInputStream(socket.inputStream)
                        val output = DataOutputStream(socket.outputStream)
                        val pairing = com.wesh.app.nexus.WeshPairing.Session(
                            com.wesh.app.nexus.WeshPairing.Role.RESPONDER, alice.fingerprint, serverTls.peerFingerprint(socket)
                        )
                        val commit = WeshWire.read(input) as WeshPacket.PairCommit
                        val nonce = pairing.receive(com.wesh.app.nexus.WeshPairing.Step.Commit(commit.commitment))
                            as com.wesh.app.nexus.WeshPairing.Step.Nonce
                        WeshWire.write(output, WeshPacket.PairNonce(nonce.nonce))
                        val reveal = WeshWire.read(input) as WeshPacket.PairReveal
                        assertEquals(null, pairing.receive(com.wesh.app.nexus.WeshPairing.Step.Reveal(reveal.nonce)))
                        pairing.code!!
                    }
                }
                val clientTls = WeshTls(null, bob.transport)
                clientTls.connect(localAddress, server.localPort).use { socket ->
                    socket.soTimeout = 5000
                    assertEquals(WeshTls.NEXUS_PROTOCOL, socket.applicationProtocol)
                    val input = DataInputStream(socket.inputStream)
                    val output = DataOutputStream(socket.outputStream)
                    val pairing = com.wesh.app.nexus.WeshPairing.Session(
                        com.wesh.app.nexus.WeshPairing.Role.INITIATOR, bob.fingerprint, clientTls.peerFingerprint(socket)
                    )
                    WeshWire.write(output, WeshPacket.PairCommit(pairing.start().commitment))
                    val nonce = WeshWire.read(input) as WeshPacket.PairNonce
                    val reveal = pairing.receive(com.wesh.app.nexus.WeshPairing.Step.Nonce(nonce.nonce))
                        as com.wesh.app.nexus.WeshPairing.Step.Reveal
                    WeshWire.write(output, WeshPacket.PairReveal(reveal.nonce))
                    assertEquals(pairing.code, responder.get(10, TimeUnit.SECONDS))
                }
            }
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun introductionStillRejectsForgedDelegations() {
        val forged = KeyStore.PrivateKeyEntry(
            eve.transport.privateKey,
            arrayOf(eve.transport.certificate, bob.transport.certificateChain.last())
        )
        assertHandshakeRejected(WeshTls(null, alice.transport), WeshTls(null, forged))
    }

    @Test
    fun fallsBackToTheWesh1ProtocolForOlderPeers() {
        val worker = Executors.newSingleThreadExecutor()
        try {
            val legacy = WeshTls(bob.fingerprint, alice.transport, arrayOf(WeshTls.LEGACY_PROTOCOL))
            legacy.listen(0, local).use { server ->
                val accepted = worker.submit<String> {
                    legacy.accept(server).use { it.applicationProtocol }
                }
                WeshTls(alice.fingerprint, bob.transport).connect(localAddress, server.localPort).use { socket ->
                    assertEquals(WeshTls.LEGACY_PROTOCOL, socket.applicationProtocol)
                }
                assertEquals(WeshTls.LEGACY_PROTOCOL, accepted.get(10, TimeUnit.SECONDS))
            }
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun rejectsMalformedFingerprint() {
        assertThrows(IllegalArgumentException::class.java) { WeshTls("invalida", alice.transport) }
    }

    private fun assertHandshakeRejected(serverTls: WeshTls, clientTls: WeshTls) {
        val worker = Executors.newSingleThreadExecutor()
        try {
            serverTls.listen(0, local).use { server ->
                val accepted = worker.submit<Boolean> {
                    try {
                        serverTls.accept(server).use { socket -> socket.outputStream.write(7) }
                        true
                    } catch (_: SSLException) {
                        false
                    } catch (_: SocketException) {
                        false
                    }
                }
                val observedRemotePayload = try {
                    clientTls.connect(localAddress, server.localPort).use { socket ->
                        socket.soTimeout = 5000
                        socket.inputStream.read() == 7
                    }
                } catch (_: SSLException) {
                    false
                } catch (_: SocketException) {
                    false
                }
                assertFalse(accepted.get(10, TimeUnit.SECONDS))
                assertFalse(observedRemotePayload)
            }
        } finally {
            worker.shutdownNow()
        }
    }

    private data class Device(val identityPublicKey: ByteArray, val transport: KeyStore.PrivateKeyEntry) {
        val fingerprint: String = MessageDigest.getInstance("SHA-256")
            .digest(identityPublicKey).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun device(): Device {
        val generator = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }
        val identity = generator.generateKeyPair()
        val principal = X500Principal("CN=Identidad local de prueba WESH")
        val now = System.currentTimeMillis()
        val certificate: X509Certificate = JcaX509CertificateConverter().getCertificate(
            JcaX509v3CertificateBuilder(
                principal, BigInteger.ONE, Date(now - 60_000), Date(now + 60_000), principal, identity.public
            ).build(JcaContentSignerBuilder("SHA256withECDSA").build(identity.private))
        )
        val transport = generator.generateKeyPair()
        val delegated = WeshTls.issueTransportIdentity(
            KeyStore.PrivateKeyEntry(identity.private, arrayOf(certificate)),
            transport.private,
            transport.public
        )
        assertTrue(delegated.certificate.publicKey.encoded.contentEquals(transport.public.encoded))
        return Device(identity.public.encoded, delegated)
    }
}
