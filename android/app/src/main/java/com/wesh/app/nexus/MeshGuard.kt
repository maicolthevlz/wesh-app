package com.wesh.app.nexus

/**
 * HyperMesh 2.0 protection against abusive or broken nodes (WESH NEXT Block B). Lab only.
 *
 * - Rate: a peer can hand us at most [Config.perMinute] envelopes to carry per minute.
 * - Quota: we carry at most [Config.perSender] envelopes from one sender for other people, so one
 *   sender cannot fill the shared queue.
 * - Strikes: an envelope that fails validation (bad signature, wrong lifetime, hop budget
 *   increased) is a strike. [Config.strikes] strikes within [Config.strikeWindowMs] stop us from
 *   carrying anything from that peer for [Config.banMs]. The peer can still talk to us directly.
 *
 * Pure logic with an injected clock; tested on the JVM.
 */
class MeshGuard(
    private val clock: () -> Long,
    private val config: Config = Config(),
) {
    data class Config(
        val perMinute: Int = 16,
        val perSender: Int = 40,
        val strikes: Int = 3,
        val strikeWindowMs: Long = 60 * 60_000L,
        val banMs: Long = 6 * 60 * 60_000L,
    )

    enum class Verdict { ACCEPT, RATE_LIMITED, QUOTA, BANNED }

    private val accepted = HashMap<String, ArrayDeque<Long>>()
    private val strikes = HashMap<String, ArrayDeque<Long>>()
    private val bannedUntil = HashMap<String, Long>()

    /** Whether to carry one more envelope handed over by [peer] from [sender], who already has [held] with us. */
    @Synchronized
    fun admit(peer: String, sender: String, held: Int): Verdict {
        val now = clock()
        if (banned(peer, now)) return Verdict.BANNED
        if (held >= config.perSender) return Verdict.QUOTA
        val window = accepted.getOrPut(peer) { ArrayDeque() }
        while (window.isNotEmpty() && now - window.first() >= 60_000L) window.removeFirst()
        if (window.size >= config.perMinute) return Verdict.RATE_LIMITED
        window.addLast(now)
        return Verdict.ACCEPT
    }

    /** [peer] handed us an envelope that failed validation. */
    @Synchronized
    fun strike(peer: String) {
        val now = clock()
        val list = strikes.getOrPut(peer) { ArrayDeque() }
        while (list.isNotEmpty() && now - list.first() >= config.strikeWindowMs) list.removeFirst()
        list.addLast(now)
        if (list.size >= config.strikes) {
            bannedUntil[peer] = now + config.banMs
            list.clear()
        }
    }

    @Synchronized
    fun banned(peer: String): Boolean = banned(peer, clock())

    private fun banned(peer: String, now: Long): Boolean {
        val until = bannedUntil[peer] ?: return false
        if (now < until) return true
        bannedUntil.remove(peer)
        return false
    }
}
