package com.wesh.app.nexus

import com.wesh.app.nexus.MeshRouter.Action
import com.wesh.app.nexus.MeshRouter.Item
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MeshRouterTest {
    private var now = 10_000_000L
    private val router = MeshRouter({ now })
    private val me = "0".repeat(64)
    private val alice = "a".repeat(64)
    private val bob = "b".repeat(64)
    private val carol = "c".repeat(64)

    private fun item(copies: Int = 6, recipient: String = bob, receipt: Boolean = false, id: String = "1") =
        Item(id, alice, recipient, copies, receipt, now + 60_000)

    @Test fun meetingSomeoneRaisesTheirPredictability() {
        router.encountered(bob)
        assertEquals(0.75, router.predictability(bob), 1e-9)
        router.encountered(bob)
        assertEquals(0.9375, router.predictability(bob), 1e-9)
    }

    @Test fun predictabilityFadesWithTime() {
        router.encountered(bob)
        now += 10 * 60_000L * 10
        assertEquals(0.75 * Math.pow(0.98, 10.0), router.predictability(bob), 1e-9)
    }

    @Test fun learnsTransitivelyButNeverAboutItselfOrThePeer() {
        router.encountered(carol)
        router.learn(carol, me, mapOf(bob to 0.8, me to 1.0, carol to 1.0))
        assertEquals(0.75 * 0.8 * 0.25, router.predictability(bob), 1e-9)
        assertEquals(0.0, router.predictability(me), 0.0)
        assertEquals(0.75, router.predictability(carol), 1e-9)
    }

    @Test fun ignoresReportsFromPeersWeNeverMet() {
        router.learn(carol, me, mapOf(bob to 1.0))
        assertEquals(0.0, router.predictability(bob), 0.0)
    }

    @Test fun clampsOutOfRangeReports() {
        router.encountered(carol)
        router.learn(carol, me, mapOf(bob to 7.0))
        assertEquals(0.75 * 1.0 * 0.25, router.predictability(bob), 1e-9)
    }

    @Test fun alwaysDeliversToTheRecipient() {
        assertEquals(Action.Deliver, router.decide(item(copies = 1), bob, null))
    }

    @Test fun sprayHalfTheCopiesToAPeerAtLeastAsWellPlaced() {
        assertEquals(Action.Spray(3), router.decide(item(copies = 6), carol, 0.0))
    }

    @Test fun doesNotSprayToAWorsePlacedPeer() {
        router.encountered(bob)
        assertEquals(Action.Skip, router.decide(item(copies = 6), carol, 0.1))
    }

    @Test fun lastCopyOnlyMovesToAClearlyBetterPeer() {
        router.encountered(bob)
        assertEquals(Action.Skip, router.decide(item(copies = 1), carol, 0.9))
        val stranger = item(copies = 1).copy(recipient = "d".repeat(64))
        assertEquals(Action.Skip, router.decide(stranger, carol, 0.2))
        assertEquals(Action.Handoff, router.decide(stranger, carol, 0.3))
    }

    @Test fun neverSendsBackToTheSenderNorToSilentPeersNorWithoutCopies() {
        assertEquals(Action.Skip, router.decide(item(), alice, 1.0))
        assertEquals(Action.Skip, router.decide(item(), carol, null))
        assertEquals(Action.Skip, router.decide(item(copies = 0), carol, 1.0))
    }

    @Test fun receiptsTravelOnlyToTheirRecipient() {
        assertEquals(Action.Skip, router.decide(item(receipt = true), carol, 1.0))
        assertEquals(Action.Deliver, router.decide(item(receipt = true), bob, null))
    }

    @Test fun totalCarriersNeverExceedTheInitialCopies() {
        // Every carrier keeps splitting with whoever it meets: the number of holders stays bounded.
        val holders = mutableListOf(6)
        repeat(20) {
            val next = mutableListOf<Int>()
            holders.forEach { copies ->
                when (val action = router.decide(item(copies = copies), carol, 1.0)) {
                    is Action.Spray -> { next += copies - action.copies; next += action.copies }
                    else -> next += copies
                }
            }
            holders.clear(); holders += next
        }
        assertEquals(6, holders.sum())
        assertTrue(holders.size <= 6)
    }

    @Test fun ordersDirectDeliveriesThenReceiptsThenSoonestToExpire() {
        val late = item(recipient = carol, id = "late").copy(expiresAt = now + 9_000)
        val soon = item(recipient = carol, id = "soon").copy(expiresAt = now + 1_000)
        val receipt = item(recipient = carol, receipt = true, id = "receipt").copy(expiresAt = now + 99_000)
        val direct = item(recipient = bob, id = "direct").copy(expiresAt = now + 99_000)
        assertEquals(listOf("direct", "receipt", "soon", "late"),
            router.order(listOf(late, soon, receipt, direct), bob).map { it.id })
    }

    @Test fun asksOnlyAboutRecipientsItCouldStillPassOn() {
        val questions = router.questions(listOf(item(recipient = bob), item(recipient = carol, copies = 0),
            item(recipient = carol), item(recipient = bob)), carol)
        assertEquals(listOf(bob), questions)
    }

    @Test fun answersOnlyWhatWasAskedAndCapsTheVector() {
        router.encountered(bob)
        router.encountered(carol)
        assertEquals(setOf(bob), router.vector(listOf(bob, alice)).keys)
        val many = (0 until 100).map { "%064x".format(it) }
        many.forEach(router::encountered)
        assertEquals(32, router.vector(many).size)
    }

    @Test fun survivesARestartThroughExportAndRestore() {
        router.encountered(bob)
        val other = MeshRouter({ now })
        other.restore(router.export())
        assertEquals(router.predictability(bob), other.predictability(bob), 1e-12)
    }

    @Test fun forgetsTheWeakestWhenTheTableIsFull() {
        val small = MeshRouter({ now }, MeshRouter.Config(maxEntries = 2))
        small.encountered(alice)
        small.encountered(bob); small.encountered(bob)
        small.encountered(carol); small.encountered(carol)
        assertEquals(0.0, small.predictability(alice), 0.0)
        assertTrue(small.predictability(bob) > 0)
    }
}
