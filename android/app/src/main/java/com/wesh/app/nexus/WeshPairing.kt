package com.wesh.app.nexus

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * WESH Pairing 1: verification of a new contact without typing a 64-character fingerprint.
 *
 * Runs inside a mutual TLS 1.3 session opened in introduction mode, where each side has learned
 * the other's identity fingerprint from its certificate but does not trust it yet. Both phones
 * then show the same six digits only if nobody sits in the middle:
 *
 *   initiator -> responder : Commit  C = H("commit", fpI, nI)
 *   responder -> initiator : Nonce   nR
 *   initiator -> responder : Reveal  nI   (responder checks C)
 *   both                   : code  = H("code", fpI, fpR, nI, nR) mod 10^6
 *
 * The initiator is bound to nI before seeing nR, and the responder sends nR before seeing nI,
 * so an attacker relaying two sessions matches both codes with probability 10^-6 per attempt,
 * the same model as Bluetooth numeric comparison. People compare the code and both must press
 * "Coinciden" before the contact is stored. Connecting is never trusting.
 */
object WeshPairing {
    const val NONCE_BYTES = 32
    private val fingerprintPattern = Regex("[0-9a-f]{64}")

    fun nonce(random: SecureRandom = SecureRandom()): ByteArray = ByteArray(NONCE_BYTES).also(random::nextBytes)

    fun commitment(fingerprint: String, nonce: ByteArray): ByteArray =
        hash("wesh/pair/1/commit", fingerprint.ascii(), nonce.checked())

    fun code(initiator: String, responder: String, initiatorNonce: ByteArray, responderNonce: ByteArray): String {
        require(initiator != responder) { "Pairing needs two identities" }
        val digest = hash("wesh/pair/1/code", initiator.ascii(), responder.ascii(), initiatorNonce.checked(), responderNonce.checked())
        val value = ((digest[0].toLong() and 0xff) shl 24 or ((digest[1].toLong() and 0xff) shl 16) or
            ((digest[2].toLong() and 0xff) shl 8) or (digest[3].toLong() and 0xff)) % 1_000_000
        return "%06d".format(value)
    }

    /** "482913" -> "482 913" for display. */
    fun display(code: String) = code.take(3) + " " + code.drop(3)

    private fun String.ascii(): ByteArray {
        require(fingerprintPattern.matches(this)) { "Invalid fingerprint" }
        return toByteArray(Charsets.US_ASCII)
    }

    private fun ByteArray.checked() = also { require(size == NONCE_BYTES) { "Invalid nonce" } }

    private fun hash(label: String, vararg parts: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run {
        update(label.toByteArray(Charsets.US_ASCII))
        for (part in parts) {
            update(byteArrayOf((part.size shr 8).toByte(), part.size.toByte()))
            update(part)
        }
        digest()
    }

    enum class Role { INITIATOR, RESPONDER }

    sealed interface Step {
        data class Commit(val commitment: ByteArray) : Step
        data class Nonce(val nonce: ByteArray) : Step
        data class Reveal(val nonce: ByteArray) : Step
        data class Confirm(val accepted: Boolean) : Step
    }

    enum class Outcome { PENDING, VERIFIED, REJECTED }

    /**
     * Pairing state machine for one introduction. Not thread safe: drive it from the session thread.
     * Any out-of-order or invalid step throws, and the caller closes the session.
     */
    class Session(
        val role: Role,
        private val self: String,
        val peer: String,
        random: SecureRandom = SecureRandom()
    ) {
        private val ownNonce = nonce(random)
        private var peerCommitment: ByteArray? = null
        private var peerNonce: ByteArray? = null
        private var sentNonceOrCommit = false
        private var localDecision: Boolean? = null
        private var remoteDecision: Boolean? = null
        var code: String? = null
            private set

        init {
            require(self != peer) { "Pairing needs two identities" }
            self.ascii(); peer.ascii()
        }

        /** Opening step, sent by the initiator immediately. */
        fun start(): Step.Commit {
            check(role == Role.INITIATOR && !sentNonceOrCommit)
            sentNonceOrCommit = true
            return Step.Commit(commitment(self, ownNonce))
        }

        /** Handles one step from the peer and returns the reply to send, if any. */
        fun receive(step: Step): Step? = when (step) {
            is Step.Commit -> {
                check(role == Role.RESPONDER && peerCommitment == null && step.commitment.size == 32)
                peerCommitment = step.commitment.copyOf()
                sentNonceOrCommit = true
                Step.Nonce(ownNonce.copyOf())
            }
            is Step.Nonce -> {
                check(role == Role.INITIATOR && sentNonceOrCommit && peerNonce == null)
                peerNonce = step.nonce.checked().copyOf()
                code = code(self, peer, ownNonce, step.nonce)
                Step.Reveal(ownNonce.copyOf())
            }
            is Step.Reveal -> {
                val expected = peerCommitment
                check(role == Role.RESPONDER && expected != null && peerNonce == null)
                check(MessageDigest.isEqual(expected, commitment(peer, step.nonce))) { "Commitment mismatch" }
                peerNonce = step.nonce.copyOf()
                code = code(peer, self, step.nonce, ownNonce)
                null
            }
            is Step.Confirm -> {
                check(code != null && remoteDecision == null)
                remoteDecision = step.accepted
                null
            }
        }

        /** The person on this phone compared the code. Returns the step to send. */
        fun decide(accepted: Boolean): Step.Confirm {
            check(code != null && localDecision == null)
            localDecision = accepted
            return Step.Confirm(accepted)
        }

        val outcome: Outcome
            get() = when {
                localDecision == false || remoteDecision == false -> Outcome.REJECTED
                localDecision == true && remoteDecision == true -> Outcome.VERIFIED
                else -> Outcome.PENDING
            }
    }
}
