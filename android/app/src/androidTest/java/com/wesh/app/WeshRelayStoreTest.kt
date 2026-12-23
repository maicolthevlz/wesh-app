package com.wesh.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class WeshRelayStoreTest {
    @Test
    fun signedCiphertextAndForwardHistorySurviveReopenAndExpireTogether() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val databaseName = "wesh-relay-test-${UUID.randomUUID()}.db"
        var now = 1_800_000_000_000L
        val expiry = now + 10_000
        val sender = identity()
        val receiver = identity()
        val senderPin = fingerprint(sender.public.encoded)
        val receiverPin = fingerprint(receiver.public.encoded)
        val otherPeer = "c".repeat(64)
        val recipientKeys = WeshRelayEnvelope.generateKeyPair()
        val recipientCard = WeshRelayEnvelope.signKeyCard(
            receiver.public.encoded, receiver.private, recipientKeys.publicKey
        )
        val id = UUID.randomUUID().toString()
        val body = "Mensaje privado"
        val envelope = WeshRelayEnvelope.seal(
            id, body, sender.public.encoded, sender.private, receiverPin, recipientCard, expiry, 3, now
        )

        try {
            WeshRelayStore(context, { now }, databaseName).use { store ->
                assertEquals(RelayPutResult.STORED,
                    store.storeEnvelope(id, senderPin, receiverPin, expiry, 3, 2, envelope))
                assertEquals(RelayPutResult.DUPLICATE,
                    store.storeEnvelope(id, senderPin, receiverPin, expiry, 3, 3, envelope))
                assertEquals(RelayPutResult.REJECTED,
                    store.storeEnvelope(id, senderPin, receiverPin, expiry, 3, 4, envelope))
                assertEquals(2, store.get(id)?.remainingHops)
                assertTrue(store.markForwarded(id, otherPeer))
                assertFalse(store.markForwarded(id, otherPeer))
            }
            WeshRelayStore(context, { now }, databaseName).use { store ->
                assertArrayEquals(envelope, store.get(id)?.encoded)
                assertTrue(store.pendingForPeer(otherPeer).isEmpty())
                assertEquals(id, store.pendingForPeer(receiverPin).single().id)
                assertEquals(1, store.stats().queued)
                assertTrue(store.remove(id))
                assertTrue(store.contains(id))
                assertTrue(store.pending().isEmpty())
                assertEquals(RelayPutResult.DUPLICATE,
                    store.storeEnvelope(id, senderPin, receiverPin, expiry, 3, 1, envelope))
                now = expiry
                assertFalse(store.contains(id))
                assertEquals(0, store.stats().seen)
                assertEquals(RelayPutResult.REJECTED,
                    store.storeEnvelope(id, senderPin, receiverPin, expiry, 3, 1, envelope))
            }
        } finally {
            recipientKeys.privateKey.fill(0)
            context.deleteDatabase(databaseName)
        }
    }

    private fun identity() = KeyPairGenerator.getInstance("EC").run {
        initialize(ECGenParameterSpec("secp256r1"))
        generateKeyPair()
    }

    private fun fingerprint(publicKey: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(publicKey)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
