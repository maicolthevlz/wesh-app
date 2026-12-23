package com.wesh.app.nexus

import com.wesh.app.nexus.AlwaysOnPlanner.Candidate
import com.wesh.app.nexus.AlwaysOnPlanner.Decision
import org.junit.Assert.assertEquals
import org.junit.Test

class AlwaysOnPlannerTest {
    private var now = 1_000_000L
    private val planner = AlwaysOnPlanner({ now })
    private val a = "a".repeat(64)
    private val b = "b".repeat(64)
    private val c = "c".repeat(64)

    private fun decide(vararg list: Candidate, current: String? = null, since: Long = now, busy: Boolean = false, saver: Boolean = false) =
        planner.decide(list.toList(), current, since, busy, saver)

    @Test fun connectsFirstToTheContactWithTheMostQueuedMessages() {
        assertEquals(Decision.Connect(b), decide(Candidate(a, true, 1), Candidate(b, true, 3), Candidate(c, true, 0)))
    }

    @Test fun ignoresContactsThatAreNotNearby() {
        assertEquals(Decision.Connect(c), decide(Candidate(a, false, 5), Candidate(c, true, 0)))
    }

    @Test fun neverInterruptsAnAttemptOrPairingInProgress() {
        assertEquals(Decision.Stay, decide(Candidate(a, true, 9), busy = true))
    }

    @Test fun doesNotReconnectToARecentlySyncedContactWithNothingQueued() {
        planner.synced(a)
        now += 60_000
        assertEquals(Decision.Stay, decide(Candidate(a, true, 0)))
        now += 10 * 60_000L
        assertEquals(Decision.Connect(a), decide(Candidate(a, true, 0)))
    }

    @Test fun keepsANewSessionForTheMinimumDwellTime() {
        val since = now
        now += 5_000
        assertEquals(Decision.Stay, decide(Candidate(a, true, 0), Candidate(b, true, 4), current = a, since = since))
    }

    @Test fun handsTheSlotOnOnceTheCurrentContactHasNothingQueued() {
        val since = now
        now += 25_000
        assertEquals(Decision.Rotate(a, b), decide(Candidate(a, true, 0), Candidate(b, true, 1), current = a, since = since))
    }

    @Test fun aBusyConversationYieldsAfterTheMaximumDwellWhenSomeoneElseWaits() {
        val since = now
        now += 30_000
        assertEquals(Decision.Stay, decide(Candidate(a, true, 2), Candidate(b, true, 0), current = a, since = since))
        now += 100_000
        assertEquals(Decision.Rotate(a, b), decide(Candidate(a, true, 2), Candidate(b, true, 0), current = a, since = since))
    }

    @Test fun waitingMessagesShortenTheTurnToHalfTheMaximum() {
        val since = now
        now += 61_000
        assertEquals(Decision.Rotate(a, b), decide(Candidate(a, true, 2), Candidate(b, true, 1), current = a, since = since))
    }

    @Test fun keepsTheSessionWhenNobodyElseIsDue() {
        val since = now
        now += 500_000
        assertEquals(Decision.Stay, decide(Candidate(a, true, 0), current = a, since = since))
    }

    @Test fun energySaverReleasesAnIdleSessionWhenNobodyIsDue() {
        val since = now
        now += 25_000
        assertEquals(Decision.Release, decide(Candidate(a, true, 0), current = a, since = since, saver = true))
        assertEquals(Decision.Stay, decide(Candidate(a, true, 1), current = a, since = since, saver = true))
    }

    @Test fun energySaverWaitsLongerBeforeSyncingAgain() {
        planner.synced(a)
        now += 11 * 60_000L
        assertEquals(Decision.Stay, decide(Candidate(a, true, 0), saver = true))
        assertEquals(Decision.Connect(a), decide(Candidate(a, true, 0)))
    }

    @Test fun failuresBackOffSoOneUnreachablePhoneDoesNotStarveTheOthers() {
        planner.failed(a)
        assertEquals(Decision.Connect(b), decide(Candidate(a, true, 5), Candidate(b, true, 0)))
        now += 30_000
        assertEquals(Decision.Connect(a), decide(Candidate(a, true, 5), Candidate(b, true, 0)))
        planner.failed(a)
        now += 59_000
        assertEquals(Decision.Connect(b), decide(Candidate(a, true, 5), Candidate(b, true, 0)))
    }

    @Test fun backoffIsCapped() {
        repeat(30) { planner.failed(a) }
        now += 15 * 60_000L
        assertEquals(Decision.Connect(a), decide(Candidate(a, true, 1)))
    }

    @Test fun withdrawnConsentEndsTheCurrentSessionAtOnce() {
        val since = now
        now += 1_000
        assertEquals(Decision.Release, decide(Candidate(b, false, 0), current = a, since = since))
        assertEquals(Decision.Rotate(a, b), decide(Candidate(b, true, 1), current = a, since = since))
    }

    @Test fun ordersEqualContactsByWhoWaitedLongest() {
        planner.synced(a)
        now += 1_000
        planner.synced(b)
        now += 20 * 60_000L
        assertEquals(Decision.Connect(a), decide(Candidate(b, true, 0), Candidate(a, true, 0)))
    }
}
