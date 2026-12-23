package com.wesh.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeshNexusPolicyTest {
    @Test fun prefersDirectWithLanFallback() {
        assertEquals(WeshRouteKind.DIRECT, WeshNexusPolicy.choose(true, true, null, false, false))
        assertEquals(WeshRouteKind.LAN, WeshNexusPolicy.choose(false, true, WeshRouteKind.DIRECT, true, false))
        assertNull(WeshNexusPolicy.choose(false, false, WeshRouteKind.LAN, true, false))
    }

    @Test fun avoidsFailedDirectWhileAlternativeExists() {
        assertEquals(WeshRouteKind.LAN, WeshNexusPolicy.choose(true, true, WeshRouteKind.DIRECT, false, true))
        assertEquals(WeshRouteKind.DIRECT, WeshNexusPolicy.choose(true, false, WeshRouteKind.LAN, false, true))
    }

    @Test fun keepsAnAuthenticatedRoute() {
        assertEquals(WeshRouteKind.LAN, WeshNexusPolicy.choose(true, true, WeshRouteKind.LAN, true, false))
        assertEquals(WeshRouteKind.DIRECT, WeshNexusPolicy.choose(true, true, WeshRouteKind.DIRECT, true, true))
    }

    @Test fun samePairGetsComplementaryRolesAndSameAdvertisementTag() {
        val a = "a".repeat(64)
        val b = "b".repeat(64)
        assertTrue(WeshRendezvous.host(a, b))
        assertFalse(WeshRendezvous.host(b, a))
        assertEquals(WeshRendezvous.token(a, b, 10), WeshRendezvous.token(b, a, 10))
    }

    @Test fun rotatesPairTagAndAllowsOneHourOfClockSkew() {
        val a = "a".repeat(64)
        val b = "b".repeat(64)
        val c = "c".repeat(64)
        val tag = WeshRendezvous.token(a, b, 10)
        assertNotEquals(tag, WeshRendezvous.token(a, b, 11))
        assertTrue(WeshRendezvous.matches(tag, b, a, 11))
        assertFalse(WeshRendezvous.matches(tag, b, a, 12))
        assertFalse(WeshRendezvous.matches(tag, c, a, 10))
    }
}
