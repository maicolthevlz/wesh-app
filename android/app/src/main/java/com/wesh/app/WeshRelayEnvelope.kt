package com.wesh.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ProtocolException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.UUID
import org.bouncycastle.crypto.hpke.HPKE

/**
 * Confidential, individually signed envelopes for store/carry/forward.
 * HPKE [RFC 9180], Base mode with DHKEM(P-256, HKDF-SHA256),
 * HKDF-SHA256 and AES-128-GCM. ECDSA-SHA256 uses the existing WESH identity.
 * Immutable routing metadata is signed and also authenticated as AAD.
 */
internal object WeshRelayEnvelope {
    const val MAX_WIRE_BYTES = 16_384
    const val MAX_TTL_MS = 7 * 24 * 60 * 60 * 1000L
    const val MAX_HOPS = 8
    const val MAX_BODY_BYTES = 4096
    private const val CLOCK_SKEW_MS = 5 * 60 * 1000L
    private const val MAX_SIGNATURE_BYTES = 80
    private const val MAX_SPKI_BYTES = 256
    private const val MAX_HEADER_BYTES = 512
    private const val HPKE_PUBLIC_BYTES = 65
    private const val HPKE_PRIVATE_BYTES = 32
    private const val HPKE_TAG_BYTES = 16

    private val envelopeDomain = "WESH-RELAY-ENVELOPE-1".toByteArray(Charsets.US_ASCII)
    private val keyCardDomain = "WESH-RELAY-KEYCARD-1".toByteArray(Charsets.US_ASCII)
    private val hpkeInfo = "WESH-RELAY-HPKE-1".toByteArray(Charsets.US_ASCII)
    private val fingerprintPattern = Regex("[0-9a-f]{64}")
    private val p256: ECParameterSpec by lazy {
        AlgorithmParameters.getInstance("EC").apply {
            init(ECGenParameterSpec("secp256r1"))
        }.getParameterSpec(ECParameterSpec::class.java)
    }

    // The private scalar is exportable software material. Persist only in protected storage.
    class EncryptionKeyPair(val publicKey: ByteArray, val privateKey: ByteArray)

    data class Metadata(
        val id: String,
        val sender: String,
        val recipient: String,
        val expiresAt: Long,
        val maxHops: Int
    )

    data class Opened(val metadata: Metadata, val body: String)

    private data class Header(val metadata: Metadata, val recipientKeyHash: ByteArray)
    private data class Parsed(val header: Header, val headerBytes: ByteArray, val enc: ByteArray, val ciphertext: ByteArray)

    fun generateKeyPair(): EncryptionKeyPair {
        val engine = hpke()
        val keys = engine.generatePrivateKey()
        return EncryptionKeyPair(
            engine.serializePublicKey(keys.public),
            engine.serializePrivateKey(keys.private)
        )
    }

    /**
     * Signs a dedicated HPKE public key with a WESH identity. Distribute the
     * resulting key card via an authenticated contact session or out of band.
     */
    fun signKeyCard(identityPublic: ByteArray, identityPrivate: PrivateKey, encryptionPublic: ByteArray): ByteArray {
        val signingKey = identityKey(identityPublic)
        validateHpkePublic(encryptionPublic)
        val signed = encode {
            write(keyCardDomain)
            writeSized(identityPublic)
            write(encryptionPublic)
        }
        val signature = sign(identityPrivate, signed)
        verify(signingKey, signed, signature)
        return encode {
            write(signed)
            writeSized(signature)
        }
    }

    fun readKeyCard(encoded: ByteArray, expectedFingerprint: String): ByteArray {
        val expected = fingerprintBytes(expectedFingerprint)
        if (encoded.size > MAX_HEADER_BYTES) invalid("Tarjeta de clave demasiado grande.")
        val input = dataInput(encoded)
        expect(input, keyCardDomain)
        val identityPublic = input.readSized(MAX_SPKI_BYTES)
        val encryptionPublic = input.readExact(HPKE_PUBLIC_BYTES)
        val signedSize = encoded.size - input.available()
        val signature = input.readSized(MAX_SIGNATURE_BYTES)
        input.expectEnd()
        if (!MessageDigest.isEqual(expected, digest(identityPublic))) invalid("La tarjeta pertenece a otra identidad.")
        verify(identityKey(identityPublic), encoded.copyOf(signedSize), signature)
        validateHpkePublic(encryptionPublic)
        return encryptionPublic
    }

    fun seal(
        id: String,
        body: String,
        senderPublic: ByteArray,
        senderPrivate: PrivateKey,
        recipientFingerprint: String,
        recipientCard: ByteArray,
        expiresAt: Long,
        maxHops: Int,
        now: Long = System.currentTimeMillis()
    ): ByteArray {
        val senderKey = identityKey(senderPublic)
        val uuid = UUID.fromString(id)
        if (uuid.toString() != id) invalid("UUID del mensaje no canónico.")
        val recipient = fingerprintBytes(recipientFingerprint)
        val recipientEncryptionPublic = readKeyCard(recipientCard, recipientFingerprint)
        if (MessageDigest.isEqual(digest(senderPublic), recipient)) invalid("No se puede enviar a la propia identidad.")
        validateLifetime(now, expiresAt, maxHops, now)
        val plaintext = encodeText(body)
        val header = encode {
            write(envelopeDomain)
            writeLong(uuid.mostSignificantBits)
            writeLong(uuid.leastSignificantBits)
            writeSized(senderPublic)
            write(recipient)
            write(digest(recipientEncryptionPublic))
            writeLong(now)
            writeLong(expiresAt)
            writeByte(maxHops)
        }
        val engine = hpke()
        val session = engine.setupBaseS(engine.deserializePublicKey(recipientEncryptionPublic), hpkeInfo)
        val encapsulation = session.encapsulation
        val ciphertext = try {
            session.seal(header, plaintext)
        } finally {
            plaintext.fill(0)
        }
        val signed = encode {
            writeSized(header)
            write(encapsulation)
            writeSized(ciphertext)
        }
        val signature = sign(senderPrivate, signed)
        verify(senderKey, signed, signature)
        return encode {
            write(signed)
            writeSized(signature)
        }
    }

    /** Validates signature, structure and age. A relay learns metadata, never message content. */
    fun inspect(encoded: ByteArray, now: Long = System.currentTimeMillis()): Metadata =
        parse(encoded, now).header.metadata

    /** HPKE validates AEAD integrity and proves possession of the matching decryption key. */
    fun open(
        encoded: ByteArray,
        recipientFingerprint: String,
        recipientKey: EncryptionKeyPair,
        now: Long = System.currentTimeMillis()
    ): Opened {
        val parsed = parse(encoded, now)
        val header = parsed.header
        if (!MessageDigest.isEqual(fingerprintBytes(recipientFingerprint), fingerprintBytes(header.metadata.recipient))) {
            invalid("El sobre corresponde a otro destinatario.")
        }
        if (recipientKey.privateKey.size != HPKE_PRIVATE_BYTES) invalid("Clave de descifrado inválida.")
        validateHpkePublic(recipientKey.publicKey)
        if (!MessageDigest.isEqual(digest(recipientKey.publicKey), header.recipientKeyHash)) {
            invalid("La clave de descifrado no coincide con la tarjeta del destinatario.")
        }
        val engine = hpke()
        // A supplied public key must match the actual private scalar.
        val keyPair = engine.deserializePrivateKey(recipientKey.privateKey, null)
        if (!MessageDigest.isEqual(engine.serializePublicKey(keyPair.public), recipientKey.publicKey)) {
            invalid("El par de claves de descifrado no coincide.")
        }
        val session = engine.setupBaseR(parsed.enc, keyPair, hpkeInfo)
        val plaintext = session.open(parsed.headerBytes, parsed.ciphertext)
        return try {
            if (plaintext.isEmpty() || plaintext.size > MAX_BODY_BYTES) invalid("Mensaje de tamaño inválido.")
            val body = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(plaintext)).toString()
            Opened(header.metadata, body)
        } finally {
            plaintext.fill(0)
        }
    }

    private fun parse(encoded: ByteArray, now: Long): Parsed {
        if (encoded.size !in 1..MAX_WIRE_BYTES) invalid("Tamaño del sobre inválido.")
        val input = dataInput(encoded)
        val headerBytes = input.readSized(MAX_HEADER_BYTES)
        val enc = input.readExact(HPKE_PUBLIC_BYTES)
        val ciphertext = input.readSized(MAX_BODY_BYTES + HPKE_TAG_BYTES)
        if (ciphertext.size <= HPKE_TAG_BYTES) invalid("Sobre sin contenido.")
        val signedSize = encoded.size - input.available()
        val signature = input.readSized(MAX_SIGNATURE_BYTES)
        input.expectEnd()

        val headerInput = dataInput(headerBytes)
        expect(headerInput, envelopeDomain)
        val uuid = UUID(headerInput.readLong(), headerInput.readLong()).toString()
        val senderPublic = headerInput.readSized(MAX_SPKI_BYTES)
        val sender = digest(senderPublic)
        val recipient = headerInput.readExact(32)
        val recipientKeyHash = headerInput.readExact(32)
        val issuedAt = headerInput.readLong()
        val expiresAt = headerInput.readLong()
        val maxHops = headerInput.readUnsignedByte()
        headerInput.expectEnd()

        if (MessageDigest.isEqual(sender, recipient)) invalid("Emisor y destinatario coinciden.")
        validateLifetime(issuedAt, expiresAt, maxHops, now)
        verify(identityKey(senderPublic), encoded.copyOf(signedSize), signature)
        validateHpkePublic(enc)

        return Parsed(
            Header(Metadata(uuid, hex(sender), hex(recipient), expiresAt, maxHops), recipientKeyHash),
            headerBytes, enc, ciphertext
        )
    }

    private fun validateLifetime(issuedAt: Long, expiresAt: Long, hops: Int, now: Long) {
        if (now <= 0 || now > Long.MAX_VALUE - CLOCK_SKEW_MS ||
            issuedAt <= 0 || issuedAt > now + CLOCK_SKEW_MS ||
            expiresAt <= now || expiresAt <= issuedAt ||
            expiresAt - issuedAt > MAX_TTL_MS || hops !in 1..MAX_HOPS
        ) invalid("Tiempo de vida o límite de saltos inválido.")
    }

    private fun identityKey(spki: ByteArray): ECPublicKey {
        if (spki.size !in 1..MAX_SPKI_BYTES) invalid("Clave de identidad inválida.")
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki)) as? ECPublicKey
            ?: invalid("La identidad debe ser EC P-256.")
        val params = key.params
        if (params.curve != p256.curve || params.generator != p256.generator ||
            params.order != p256.order || params.cofactor != p256.cofactor ||
            !key.encoded.contentEquals(spki)
        ) invalid("La identidad debe ser EC P-256 en formato SPKI canónico.")
        return key
    }

    private fun validateHpkePublic(encoded: ByteArray) {
        if (encoded.size != HPKE_PUBLIC_BYTES || encoded[0] != 4.toByte()) invalid("Clave HPKE inválida.")
        hpke().deserializePublicKey(encoded)
    }

    private fun hpke(): HPKE = HPKE(
        HPKE.mode_base, HPKE.kem_P256_SHA256, HPKE.kdf_HKDF_SHA256, HPKE.aead_AES_GCM128
    )

    private fun sign(key: PrivateKey, bytes: ByteArray): ByteArray =
        Signature.getInstance("SHA256withECDSA").run {
            initSign(key)
            update(bytes)
            sign()
        }.also { if (it.size !in 1..MAX_SIGNATURE_BYTES) invalid("Firma inválida.") }

    private fun verify(key: ECPublicKey, bytes: ByteArray, signature: ByteArray) {
        val verified = Signature.getInstance("SHA256withECDSA").run {
            initVerify(key)
            update(bytes)
            verify(signature)
        }
        if (!verified) invalid("Firma de identidad no válida.")
    }

    private fun encodeText(text: String): ByteArray {
        if (text.isEmpty() || text.length > MAX_BODY_BYTES) invalid("Tamaño del mensaje inválido.")
        val bytes = Charsets.UTF_8.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .encode(CharBuffer.wrap(text))
        if (bytes.remaining() !in 1..MAX_BODY_BYTES) invalid("Tamaño del mensaje inválido.")
        return ByteArray(bytes.remaining()).also { bytes.get(it) }
    }

    private fun fingerprintBytes(fingerprint: String): ByteArray {
        if (!fingerprintPattern.matches(fingerprint)) invalid("Huella de identidad inválida.")
        return ByteArray(32) { index -> fingerprint.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
    }

    private fun digest(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun dataInput(bytes: ByteArray) = DataInputStream(ByteArrayInputStream(bytes))

    private fun encode(write: DataOutputStream.() -> Unit): ByteArray {
        val output = ByteArrayOutputStream()
        DataOutputStream(output).use { it.write() }
        return output.toByteArray()
    }

    private fun DataOutputStream.writeSized(bytes: ByteArray) {
        writeShort(bytes.size)
        write(bytes)
    }

    private fun DataInputStream.readExact(size: Int): ByteArray {
        if (size > available()) invalid("Sobre truncado.")
        return ByteArray(size).also(::readFully)
    }

    private fun DataInputStream.readSized(max: Int): ByteArray {
        val size = readUnsignedShort()
        if (size !in 1..max) invalid("Campo de tamaño inválido.")
        return readExact(size)
    }

    private fun DataInputStream.expectEnd() {
        if (available() != 0) invalid("El sobre contiene campos adicionales.")
    }

    private fun expect(input: DataInputStream, version: ByteArray) {
        if (!input.readExact(version.size).contentEquals(version)) invalid("Versión del sobre incompatible.")
    }

    private fun invalid(message: String): Nothing = throw ProtocolException(message)
}
