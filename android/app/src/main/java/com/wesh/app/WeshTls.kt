package com.wesh.app

import android.net.Network
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyStore
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder

/**
 * Mutual TLS 1.3 between WESH identities.
 *
 * With a [peerFingerprint] the remote identity is pinned. With `null` the session is an
 * introduction: any valid WESH delegation is accepted and reported through [peerFingerprint],
 * and the caller must complete WESH Pair 1 (short code compared on both screens) before it
 * trusts that identity. Introduction mode never marks anyone as a contact by itself.
 */
internal class WeshTls internal constructor(
    peerFingerprint: String?,
    localIdentity: KeyStore.PrivateKeyEntry,
    private val protocols: Array<String> = APPLICATION_PROTOCOLS
) {
    constructor(peerFingerprint: String?) : this(peerFingerprint, androidIdentity())

    private val pin = PeerPin(peerFingerprint)
    private val context = SSLContext.getInstance(PROTOCOL).apply {
        init(arrayOf<KeyManager>(IdentityKeyManager(localIdentity)), arrayOf<TrustManager>(pin), null)
    }

    fun listen(port: Int, bindAddress: InetAddress): SSLServerSocket {
        val server = context.serverSocketFactory.createServerSocket() as SSLServerSocket
        try {
            server.enabledProtocols = arrayOf(PROTOCOL)
            server.needClientAuth = true
            server.reuseAddress = true
            server.bind(InetSocketAddress(bindAddress, port))
            return server
        } catch (failure: Exception) {
            runCatching { server.close() }
            throw failure
        }
    }

    fun connect(host: String, port: Int, network: Network? = null): SSLSocket {
        val socket = context.socketFactory.createSocket() as SSLSocket
        return authenticate(socket, client = true) {
            network?.bindSocket(socket)
            socket.connect(InetSocketAddress(host, port), TIMEOUT_MS)
        }
    }

    fun accept(server: SSLServerSocket): SSLSocket =
        authenticate(server.accept() as SSLSocket, client = false)

    fun overSocket(socket: Socket, client: Boolean): SSLSocket {
        val tls = context.socketFactory.createSocket(socket, "localhost", socket.port, true) as SSLSocket
        return authenticate(tls, client)
    }

    fun peerPublicKey(socket: SSLSocket): ByteArray {
        val chain = socket.session.peerCertificates.map { certificate ->
            certificate as? X509Certificate
                ?: throw CertificateException("El par presentó un certificado incompatible.")
        }
        return pin.verify(chain)
    }

    /** SHA-256 fingerprint of the authenticated remote WESH identity. */
    fun peerFingerprint(socket: SSLSocket): String =
        MessageDigest.getInstance("SHA-256").digest(peerPublicKey(socket))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun authenticate(
        socket: SSLSocket,
        client: Boolean,
        connect: () -> Unit = {}
    ): SSLSocket {
        try {
            socket.useClientMode = client
            socket.enabledProtocols = arrayOf(PROTOCOL)
            socket.sslParameters = socket.sslParameters.apply { applicationProtocols = this@WeshTls.protocols.copyOf() }
            if (!client) socket.needClientAuth = true
            socket.soTimeout = TIMEOUT_MS
            connect()
            socket.startHandshake()
            peerPublicKey(socket)
            socket.soTimeout = 0
            return socket
        } catch (failure: Exception) {
            runCatching { socket.close() }
            throw failure
        }
    }

    private class PeerPin(fingerprint: String?) : X509TrustManager {
        private val expected = fingerprint?.let(::decodeFingerprint)

        fun verify(chain: List<X509Certificate>): ByteArray {
            if (chain.size != 2) throw CertificateException("El par debe presentar su certificado TLS y su identidad WESH.")
            val (certificate, identity) = chain
            val publicKey = identity.publicKey
            val encoded = publicKey.encoded
            if (publicKey.algorithm != "EC" || encoded == null) {
                throw CertificateException("La clave del par no es una identidad WESH compatible.")
            }
            val actual = MessageDigest.getInstance("SHA-256").digest(encoded)
            if (expected != null && !MessageDigest.isEqual(expected, actual)) {
                throw CertificateException("La identidad remota no coincide con la huella verificada.")
            }
            identity.checkValidity()
            certificate.checkValidity()
            if (certificate.issuerX500Principal != identity.subjectX500Principal ||
                certificate.publicKey.algorithm != "EC" ||
                certificate.basicConstraints != -1 ||
                certificate.keyUsage?.getOrNull(0) != true ||
                certificate.extendedKeyUsage?.containsAll(TLS_KEY_USAGES) != true ||
                certificate.sigAlgOID != ECDSA_SHA256_OID
            ) throw CertificateException("El certificado TLS del par no es una delegación WESH válida.")
            try {
                certificate.verify(publicKey)
            } catch (failure: java.security.GeneralSecurityException) {
                throw CertificateException("La identidad del par no firmó el certificado TLS.", failure)
            }
            return encoded
        }

        private fun checkPeer(chain: Array<out X509Certificate>?) {
            verify(chain?.asList().orEmpty())
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
            checkPeer(chain)

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) =
            checkPeer(chain)

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private class IdentityKeyManager(entry: KeyStore.PrivateKeyEntry) : X509ExtendedKeyManager() {
        private val key = entry.privateKey
        private val chain = entry.certificateChain.map { it as X509Certificate }.toTypedArray()

        private fun choose(keyType: String?): String? =
            if (keyType == "EC" || keyType == "EC_EC") TRANSPORT_ALIAS else null

        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
            choose(keyType)?.let { arrayOf(it) }

        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
            choose(keyType)?.let { arrayOf(it) }

        override fun chooseClientAlias(
            keyTypes: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?
        ): String? = keyTypes?.firstNotNullOfOrNull(::choose)

        override fun chooseServerAlias(
            keyType: String?, issuers: Array<out Principal>?, socket: Socket?
        ): String? = choose(keyType)

        override fun chooseEngineClientAlias(
            keyTypes: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?
        ): String? = keyTypes?.firstNotNullOfOrNull(::choose)

        override fun chooseEngineServerAlias(
            keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?
        ): String? = choose(keyType)

        override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
            if (alias == TRANSPORT_ALIAS) chain.copyOf() else null

        override fun getPrivateKey(alias: String?): PrivateKey? =
            if (alias == TRANSPORT_ALIAS) key else null
    }

    companion object {
        private const val PROTOCOL = "TLSv1.3"
        /** wesh/2 adds pairing and presence frames; wesh-relay/1 keeps WESH 1.0 peers working. */
        const val NEXUS_PROTOCOL = "wesh/2"
        const val LEGACY_PROTOCOL = "wesh-relay/1"
        internal val APPLICATION_PROTOCOLS = arrayOf(NEXUS_PROTOCOL, LEGACY_PROTOCOL)
        private const val TIMEOUT_MS = 10_000
        private const val IDENTITY_ALIAS = "wesh.identity.signing.v1"
        private const val TRANSPORT_ALIAS = "wesh.transport.tls.v1"
        private const val ECDSA_SHA256_OID = "1.2.840.10045.4.3.2"
        private val TLS_KEY_USAGES = listOf(KeyPurposeId.id_kp_clientAuth.id, KeyPurposeId.id_kp_serverAuth.id)
        private val fingerprintPattern = Regex("[a-fA-F0-9]{64}")

        private fun decodeFingerprint(fingerprint: String): ByteArray {
            val hex = fingerprint.trim()
            require(fingerprintPattern.matches(hex)) { "Ingresa una huella SHA-256 de 64 caracteres hexadecimales." }
            return ByteArray(32) { index -> hex.substring(2 * index, 2 * index + 2).toInt(16).toByte() }
        }

        @Synchronized
        private fun androidIdentity(): KeyStore.PrivateKeyEntry {
            val keystore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val identity = keystore.getEntry(IDENTITY_ALIAS, null) as? KeyStore.PrivateKeyEntry
                ?: error("Abre tu perfil para crear la identidad WESH antes de conectar.")
            if (!keystore.containsAlias(TRANSPORT_ALIAS)) {
                val specification = KeyGenParameterSpec.Builder(TRANSPORT_ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                    .build()
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                    initialize(specification)
                    generateKeyPair()
                }
            }
            val transport = keystore.getEntry(TRANSPORT_ALIAS, null) as KeyStore.PrivateKeyEntry
            return issueTransportIdentity(identity, transport.privateKey, transport.certificate.publicKey)
        }

        internal fun issueTransportIdentity(
            identity: KeyStore.PrivateKeyEntry,
            transportKey: PrivateKey,
            transportPublic: PublicKey
        ): KeyStore.PrivateKeyEntry {
            val now = System.currentTimeMillis()
            val signerCertificate = identity.certificate as X509Certificate
            val builder = JcaX509v3CertificateBuilder(
                signerCertificate.subjectX500Principal,
                BigInteger(159, SecureRandom()).add(BigInteger.ONE),
                Date(now - TimeUnit.DAYS.toMillis(1)),
                Date(now + TimeUnit.DAYS.toMillis(7)),
                X500Principal("CN=WESH TLS Transport"),
                transportPublic
            )
                .addExtension(Extension.basicConstraints, true, BasicConstraints(false))
                .addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.digitalSignature))
                .addExtension(
                    Extension.extendedKeyUsage,
                    false,
                    ExtendedKeyUsage(arrayOf(KeyPurposeId.id_kp_clientAuth, KeyPurposeId.id_kp_serverAuth))
                )
            val signer = JcaContentSignerBuilder("SHA256withECDSA").build(identity.privateKey)
            val delegated = JcaX509CertificateConverter().getCertificate(builder.build(signer))
            return KeyStore.PrivateKeyEntry(transportKey, arrayOf(delegated, signerCertificate))
        }
    }
}
