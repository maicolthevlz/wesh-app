package com.wesh.app

import java.nio.ByteBuffer
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WeshRelayEnvelopeTest {
    private val now = 1_800_000_000_000L
    private val sender = identity()
    private val recipient = identity()
    private val thirdParty = identity()
    private val recipientKey = WeshRelayEnvelope.generateKeyPair()
    private val thirdPartyKey = WeshRelayEnvelope.generateKeyPair()
    private val recipientFingerprint = fingerprint(recipient)
    private val messageId = UUID.randomUUID().toString()
    private val expiresAt = now + 1000L
    private val card = card(recipient, recipientKey)

    @Test
    fun opaqueEnvelopeDecryptsAtRecipientAndRelayCanInspectAuthenticatedHeader() {
        val first = seal("Hola mundo ☀")
        val second = seal("Hola mundo ☀")
        assertFalse(first.contentEquals(second))
        assertFalse(String(first, Charsets.UTF_8).contains("Hola mundo"))
        val metadata = WeshRelayEnvelope.inspect(first, now)
        assertEquals(messageId, metadata.id)
        assertEquals(fingerprint(sender), metadata.sender)
        assertEquals(recipientFingerprint, metadata.recipient)
        assertEquals(expiresAt, metadata.expiresAt)
        assertEquals(3, metadata.maxHops)
        val opened = WeshRelayEnvelope.open(first, recipientFingerprint, recipientKey, now)
        assertEquals(metadata, opened.metadata)
        assertEquals("Hola mundo ☀", opened.body)
    }

    @Test
    fun rejectsWrongRecipientAndWrongDecryptionKey() {
        val wire = seal("test")
        assertTrue(runCatching {
            WeshRelayEnvelope.open(wire, fingerprint(thirdParty), thirdPartyKey, now)
        }.isFailure)
        assertTrue(runCatching {
            WeshRelayEnvelope.open(wire, recipientFingerprint, thirdPartyKey, now)
        }.isFailure)
        val mismatched = WeshRelayEnvelope.EncryptionKeyPair(recipientKey.publicKey, thirdPartyKey.privateKey)
        assertTrue(runCatching {
            WeshRelayEnvelope.open(wire, recipientFingerprint, mismatched, now)
        }.isFailure)
    }

    @Test
    fun rejectsTamperingWithSignedHeaderCiphertextOrSignature() {
        val wire = seal("test")
        val headerSize = ByteBuffer.wrap(wire).short.toInt() and 0xffff
        for (offset in listOf(2 + headerSize - 1, 2 + headerSize + 65 + 2, wire.lastIndex)) {
            val corrupted = wire.copyOf()
            corrupted[offset] = (corrupted[offset].toInt() xor 1).toByte()
            assertTrue("offset=$offset", runCatching {
                WeshRelayEnvelope.inspect(corrupted, now)
            }.isFailure)
        }
    }

    @Test
    fun rejectsCiphertextEvenIfTamperingWasAuthoredByValidSender() {
        val wire = seal("test")
        val sizes = ByteBuffer.wrap(wire)
        val headerSize = sizes.short.toInt() and 0xffff
        val ciphertextSizeOffset = 2 + headerSize + 65
        sizes.position(ciphertextSizeOffset)
        val ciphertextSize = sizes.short.toInt() and 0xffff
        val signedSize = ciphertextSizeOffset + 2 + ciphertextSize
        val signed = wire.copyOf(signedSize)
        signed[signed.lastIndex] = (signed.last().toInt() xor 1).toByte()
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(sender.private)
            update(signed)
            sign()
        }
        val modified = signed + ByteBuffer.allocate(2).putShort(signature.size.toShort()).array() + signature
        assertEquals(messageId, WeshRelayEnvelope.inspect(modified, now).id)
        assertTrue(runCatching {
            WeshRelayEnvelope.open(modified, recipientFingerprint, recipientKey, now)
        }.isFailure)
    }

    @Test
    fun verifiesKeyCardsAndRejectsKeySubstitution() {
        assertTrue(WeshRelayEnvelope.readKeyCard(card, recipientFingerprint).contentEquals(recipientKey.publicKey))
        assertTrue(runCatching {
            WeshRelayEnvelope.readKeyCard(card(thirdParty, thirdPartyKey), recipientFingerprint)
        }.isFailure)
        val corrupted = card.copyOf()
        corrupted[corrupted.lastIndex] = (corrupted.last().toInt() xor 1).toByte()
        assertTrue(runCatching { WeshRelayEnvelope.readKeyCard(corrupted, recipientFingerprint) }.isFailure)
        assertTrue(runCatching {
            WeshRelayEnvelope.signKeyCard(recipient.public.encoded, thirdParty.private, recipientKey.publicKey)
        }.isFailure)
    }

    @Test
    fun boundsLifetimeHopBudgetAndWireSize() {
        val wire = seal("test")
        assertTrue(runCatching { WeshRelayEnvelope.inspect(wire, expiresAt) }.isFailure)
        assertTrue(runCatching { seal("test", expiry = now + WeshRelayEnvelope.MAX_TTL_MS + 1) }.isFailure)
        assertTrue(runCatching { seal("test", hops = 0) }.isFailure)
        assertTrue(runCatching { seal("test", hops = 9) }.isFailure)
        val limit = "a".repeat(WeshRelayEnvelope.MAX_BODY_BYTES)
        assertEquals(limit, WeshRelayEnvelope.open(seal(limit), recipientFingerprint, recipientKey, now).body)
        assertTrue(runCatching { seal(limit + "b") }.isFailure)
        assertTrue(runCatching { seal("é".repeat(2049)) }.isFailure)
        assertTrue(runCatching { seal("\ud800") }.isFailure)
        for (bad in listOf(wire.copyOf(wire.size - 1), wire + byteArrayOf(0), ByteArray(16385), byteArrayOf())) {
            assertTrue(runCatching { WeshRelayEnvelope.inspect(bad, now) }.isFailure)
        }
    }

    private fun seal(body: String, expiry: Long = expiresAt, hops: Int = 3): ByteArray =
        WeshRelayEnvelope.seal(
            messageId, body, sender.public.encoded, sender.private,
            recipientFingerprint, card, expiry, hops, now
        )

    private fun card(identity: KeyPair, key: WeshRelayEnvelope.EncryptionKeyPair): ByteArray =
        WeshRelayEnvelope.signKeyCard(identity.public.encoded, identity.private, key.publicKey)

    private fun identity(): KeyPair = KeyPairGenerator.getInstance("EC").run {
        initialize(ECGenParameterSpec("secp256r1"))
        generateKeyPair()
    }

    private fun fingerprint(identity: KeyPair): String =
        MessageDigest.getInstance("SHA-256").digest(identity.public.encoded)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
