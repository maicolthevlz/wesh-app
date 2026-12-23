package com.wesh.app.nexus

import com.wesh.app.nexus.MeshGuard.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MeshGuardTest {
    private var now = 1_000_000L
    private val guard = MeshGuard({ now })
    private val peer = "p".repeat(64)
    private val sender = "s".repeat(64)

    @Test fun acceptsUpToTheRatePerMinute() {
        repeat(16) { assertEquals(Verdict.ACCEPT, guard.admit(peer, sender, 0)) }
        assertEquals(Verdict.RATE_LIMITED, guard.admit(peer, sender, 0))
        now += 60_000
        assertEquals(Verdict.ACCEPT, guard.admit(peer, sender, 0))
    }

    @Test fun limitsHowMuchOneSenderCanStoreWithUs() {
        assertEquals(Verdict.QUOTA, guard.admit(peer, sender, 40))
        assertEquals(Verdict.ACCEPT, guard.admit(peer, sender, 39))
    }

    @Test fun threeStrikesInAnHourBanThePeerForSixHours() {
        repeat(3) { guard.strike(peer) }
        assertTrue(guard.banned(peer))
        assertEquals(Verdict.BANNED, guard.admit(peer, sender, 0))
        now += 6 * 60 * 60_000L
        assertFalse(guard.banned(peer))
    }

    @Test fun strikesSpreadOverMoreThanAnHourDoNotBan() {
        guard.strike(peer)
        guard.strike(peer)
        now += 60 * 60_000L
        guard.strike(peer)
        assertFalse(guard.banned(peer))
    }

    @Test fun aBanOnOnePeerDoesNotAffectOthers() {
        repeat(3) { guard.strike(peer) }
        assertEquals(Verdict.ACCEPT, guard.admit("q".repeat(64), sender, 0))
    }
}
