package com.wesh.app.nexus

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PresenceBeaconTest {
    private val alice = ByteArray(32) { 1 }
    private val bob = ByteArray(32) { 2 }
    private val fpAlice = "a".repeat(64)
    private val epochMs = PresenceBeacon.EPOCH_MS

    @Test fun idRotatesEveryEpochAndDiffersPerIdentity() {
        val now = 100 * epochMs
        assertNotEquals(PresenceBeacon.id(alice, 100), PresenceBeacon.id(alice, 101))
        assertNotEquals(PresenceBeacon.id(alice, 100), PresenceBeacon.id(bob, 100))
        assertEquals(PresenceBeacon.id(alice, 100), PresenceBeacon.advert(alice, now + epochMs - 1, 0).id)
        assertEquals(16, PresenceBeacon.id(alice, 100).length)
    }

    @Test fun wireFormatFitsScanResponseAndRoundTrips() {
        val advert = PresenceBeacon.advert(alice, 5 * epochMs, PresenceBeacon.FLAG_OPEN_TO_INTRODUCTIONS)
        val bytes = PresenceBeacon.encode(advert)
        assertTrue(bytes.size <= 13)
        assertEquals(advert, PresenceBeacon.decode(bytes))
        assertEquals(advert, PresenceBeacon.decodeText(PresenceBeacon.encodeText(advert)))
        assertTrue(advert.openToIntroductions)
    }

    @Test fun malformedBeaconsAreIgnoredWithoutThrowing() {
        val good = PresenceBeacon.encode(PresenceBeacon.advert(alice, 0, 0))
        assertNull(PresenceBeacon.decode(null))
        assertNull(PresenceBeacon.decode(good.copyOf(9)))
        assertNull(PresenceBeacon.decode(good.copyOf().also { it[0] = 2 }))
        assertNull(PresenceBeacon.decode(good.copyOf().also { it[1] = 0x40 }))
        assertNull(PresenceBeacon.decodeText("zz".repeat(10)))
        assertNull(PresenceBeacon.decodeText("AB".repeat(10)))
    }

    @Test fun contactsResolveWithOneEpochOfSkewStrangersDoNot() {
        val resolver = PresenceBeacon.Resolver(mapOf(fpAlice to alice))
        val now = 50 * epochMs + 10
        assertEquals(fpAlice, resolver.resolve(PresenceBeacon.Advert(PresenceBeacon.id(alice, 49), 0), now))
        assertEquals(fpAlice, resolver.resolve(PresenceBeacon.Advert(PresenceBeacon.id(alice, 51), 0), now))
        assertNull(resolver.resolve(PresenceBeacon.Advert(PresenceBeacon.id(alice, 52), 0), now))
        assertNull(resolver.resolve(PresenceBeacon.Advert(PresenceBeacon.id(bob, 50), 0), now))
    }

    @Test fun resolverKeepsItsOwnCopyOfSecrets() {
        val secret = alice.copyOf()
        val resolver = PresenceBeacon.Resolver(mapOf(fpAlice to secret))
        secret.fill(9)
        assertEquals(fpAlice, resolver.resolve(PresenceBeacon.Advert(PresenceBeacon.id(alice, 0), 0), 0))
        assertArrayEquals(ByteArray(32) { 9 }, secret)
    }
}
