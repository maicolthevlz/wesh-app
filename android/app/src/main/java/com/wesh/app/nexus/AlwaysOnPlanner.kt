package com.wesh.app.nexus

/**
 * Always On 2.0 (WESH NEXT Block B): decides which consented contact the background service
 * talks to next.
 *
 * The session engine holds one authenticated session at a time, so "connected to everyone" is
 * a fair rotation: contacts with queued messages first, then contacts not synced for a while.
 * A session is kept for at least [Config.minDwellMs] so its queue and receipts can flow, and is
 * handed to someone else once [Config.maxDwellMs] passes while another contact is waiting.
 * Failures back off exponentially per contact so one unreachable phone never starves the rest.
 *
 * Pure logic: no Android types, the clock is injected, so the policy is tested on the JVM.
 */
class AlwaysOnPlanner(
    private val clock: () -> Long,
    private val config: Config = Config(),
) {
    data class Config(
        val minDwellMs: Long = 20_000,
        val maxDwellMs: Long = 120_000,
        val syncIntervalMs: Long = 10 * 60_000L,
        val saverSyncIntervalMs: Long = 30 * 60_000L,
        val baseBackoffMs: Long = 30_000,
        val maxBackoffMs: Long = 15 * 60_000L,
    )

    /** A consented contact as the service sees it right now. */
    data class Candidate(val fingerprint: String, val visible: Boolean, val pending: Int)

    sealed interface Decision {
        /** Keep what is happening: a live session, a connection attempt or an idle listener. */
        data object Stay : Decision
        /** Nobody is due; with energy saver the current session is closed to save radio time. */
        data object Release : Decision
        data class Connect(val fingerprint: String) : Decision
        data class Rotate(val from: String, val to: String) : Decision
    }

    private val lastSync = HashMap<String, Long>()
    private val failures = HashMap<String, Int>()
    private val retryAt = HashMap<String, Long>()

    fun synced(fingerprint: String) {
        lastSync[fingerprint] = clock()
        failures.remove(fingerprint)
        retryAt.remove(fingerprint)
    }

    fun failed(fingerprint: String) {
        val count = (failures[fingerprint] ?: 0) + 1
        failures[fingerprint] = count
        val delay = (config.baseBackoffMs shl (count - 1).coerceAtMost(20)).coerceAtMost(config.maxBackoffMs)
        retryAt[fingerprint] = clock() + delay
    }

    /** Drops state for contacts that lost consent or were deleted. */
    fun retain(fingerprints: Set<String>) {
        lastSync.keys.retainAll(fingerprints)
        failures.keys.retainAll(fingerprints)
        retryAt.keys.retainAll(fingerprints)
    }

    /**
     * @param current the authenticated peer, if any.
     * @param currentSinceMs when that session authenticated.
     * @param busy true while an attempt or a pairing is in progress; never interrupted.
     */
    fun decide(
        candidates: Collection<Candidate>,
        current: String?,
        currentSinceMs: Long,
        busy: Boolean,
        energySaver: Boolean,
    ): Decision {
        if (busy) return Decision.Stay
        val now = clock()
        val interval = if (energySaver) config.saverSyncIntervalMs else config.syncIntervalMs
        val due = candidates
            .filter { it.visible && it.fingerprint != current && now >= (retryAt[it.fingerprint] ?: 0L) }
            .filter { it.pending > 0 || now - (lastSync[it.fingerprint] ?: Long.MIN_VALUE / 2) >= interval }
            .sortedWith(
                compareByDescending<Candidate> { it.pending > 0 }
                    .thenByDescending { it.pending }
                    .thenBy { lastSync[it.fingerprint] ?: Long.MIN_VALUE }
                    .thenBy { it.fingerprint }
            )
        val next = due.firstOrNull()
        if (current == null) return next?.let { Decision.Connect(it.fingerprint) } ?: Decision.Stay

        val mine = candidates.firstOrNull { it.fingerprint == current }
        val dwell = now - currentSinceMs
        if (mine == null) {
            // Consent was withdrawn or the contact was blocked: hand the slot on at once.
            return next?.let { Decision.Rotate(current, it.fingerprint) } ?: Decision.Release
        }
        if (dwell < config.minDwellMs) return Decision.Stay
        if (next != null) {
            val waitingWithMessages = next.pending > 0
            val iAmDone = mine.pending == 0
            if (iAmDone || dwell >= config.maxDwellMs || (waitingWithMessages && dwell >= config.maxDwellMs / 2)) {
                return Decision.Rotate(current, next.fingerprint)
            }
            return Decision.Stay
        }
        return if (energySaver && mine.pending == 0) Decision.Release else Decision.Stay
    }
}
