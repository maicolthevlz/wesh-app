package com.wesh.app.nexus

import java.security.SecureRandom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WeshPairingTest {
    private val alice = "1".repeat(64)
    private val bob = "2".repeat(64)
    private val mallory = "3".repeat(64)

    private fun run(initiator: WeshPairing.Session, responder: WeshPairing.Session) {
        val nonce = responder.receive(initiator.start())!!
        val reveal = initiator.receive(nonce)!!
        assertNull(responder.receive(reveal))
    }

    @Test fun honestPeersSeeTheSameSixDigitsAndBothMustAccept() {
        val a = WeshPairing.Session(WeshPairing.Role.INITIATOR, alice, bob)
        val b = WeshPairing.Session(WeshPairing.Role.RESPONDER, bob, alice)
        run(a, b)
        assertEquals(a.code, b.code)
        assertTrue(Regex("[0-9]{6}").matches(a.code!!))
        assertEquals(WeshPairing.Outcome.PENDING, a.outcome)
        b.receive(a.decide(true))
        assertEquals(WeshPairing.Outcome.PENDING, a.outcome)
        a.receive(b.decide(true))
        assertEquals(WeshPairing.Outcome.VERIFIED, a.outcome)
        assertEquals(WeshPairing.Outcome.VERIFIED, b.outcome)
    }

    @Test fun eitherSideCanReject() {
        val a = WeshPairing.Session(WeshPairing.Role.INITIATOR, alice, bob)
        val b = WeshPairing.Session(WeshPairing.Role.RESPONDER, bob, alice)
        run(a, b)
        b.receive(a.decide(true))
        a.receive(b.decide(false))
        assertEquals(WeshPairing.Outcome.REJECTED, a.outcome)
        assertEquals(WeshPairing.Outcome.REJECTED, b.outcome)
    }

    @Test fun relayingAttackerGetsDifferentCodesOnEachSide() {
        // Alice pairs with Mallory (thinking it is Bob); Mallory pairs with Bob (posing as Alice).
        var matches = 0
        repeat(200) {
            val a = WeshPairing.Session(WeshPairing.Role.INITIATOR, alice, mallory)
            val mToA = WeshPairing.Session(WeshPairing.Role.RESPONDER, mallory, alice)
            val mToB = WeshPairing.Session(WeshPairing.Role.INITIATOR, mallory, bob)
            val b = WeshPairing.Session(WeshPairing.Role.RESPONDER, bob, mallory)
            run(a, mToA); run(mToB, b)
            if (a.code == b.code) matches++
        }
        assertTrue("codes collided $matches times", matches <= 1)
    }

    @Test fun revealThatDoesNotMatchCommitmentIsRejected() {
        val b = WeshPairing.Session(WeshPairing.Role.RESPONDER, bob, alice)
        b.receive(WeshPairing.Step.Commit(WeshPairing.commitment(alice, ByteArray(32) { 1 })))
        assertThrows(IllegalStateException::class.java) { b.receive(WeshPairing.Step.Reveal(ByteArray(32) { 2 })) }
    }

    @Test fun outOfOrderStepsAndSelfPairingFail() {
        val a = WeshPairing.Session(WeshPairing.Role.INITIATOR, alice, bob)
        assertThrows(IllegalStateException::class.java) { a.receive(WeshPairing.Step.Nonce(ByteArray(32))) }
        assertThrows(IllegalStateException::class.java) { a.decide(true) }
        assertThrows(IllegalArgumentException::class.java) { WeshPairing.Session(WeshPairing.Role.INITIATOR, alice, alice) }
    }

    @Test fun codeIsUniformEnoughAndBoundToBothIdentities() {
        val random = SecureRandom()
        val nI = WeshPairing.nonce(random); val nR = WeshPairing.nonce(random)
        assertNotEquals(WeshPairing.code(alice, bob, nI, nR), WeshPairing.code(alice, mallory, nI, nR))
        assertEquals("482 913", WeshPairing.display("482913"))
        val firstDigits = (0 until 2000).map { WeshPairing.code(alice, bob, WeshPairing.nonce(random), nR)[0] }.toSet()
        assertEquals(10, firstDigits.size)
    }

    @Test fun inviteCarriesOnlyTheFingerprint() {
        assertEquals("WESH:1:$alice", WeshInvite.encode(alice))
        assertEquals(alice, WeshInvite.decode(" WESH:1:$alice\n"))
        val lettered = "ab".repeat(32)
        assertEquals(lettered, WeshInvite.decode("WESH:1:$lettered"))
        assertNull(WeshInvite.decode("WESH:1:${lettered.uppercase()}"))
        assertNull(WeshInvite.decode("https://example.com/?WESH:1:$alice"))
    }
}
