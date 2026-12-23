package com.wesh.app.nexus

import kotlin.math.pow

/**
 * HyperMesh 2.0 routing (WESH NEXT Block B). Lab only until it passes physical tests.
 *
 * Replaces "give a copy to every willing contact" with delay-tolerant routing in the style of
 * PRoPHET (RFC 6693) gated binary Spray and Wait:
 *
 * - Each phone keeps a delivery predictability P(x) for the people it meets. Meeting x raises
 *   it, time lowers it, and what a peer reports about x raises it transitively.
 * - A message starts with a fixed number of copies ([Config.initialCopies]). While a carrier
 *   holds more than one copy it gives half to a peer that is at least as likely to meet the
 *   recipient. With one copy left it only delivers to the recipient, or hands that last copy to a
 *   peer that is clearly better placed. So a message never has more than [Config.initialCopies]
 *   carriers: no flooding.
 * - Peers report P only for the recipients the carrier asks about, which the envelopes already
 *   expose, so the exchange does not reveal anyone's full contact list.
 *
 * Pure logic: no Android types, the clock is injected, so the policy is tested on the JVM.
 */
class MeshRouter(
    private val clock: () -> Long,
    private val config: Config = Config(),
) {
    data class Config(
        val pInit: Double = 0.75,
        val beta: Double = 0.25,
        val gamma: Double = 0.98,
        val agingUnitMs: Long = 10 * 60_000L,
        val initialCopies: Int = 6,
        val handoffMargin: Double = 0.25,
        val maxVector: Int = 32,
        val maxEntries: Int = 200,
        val floor: Double = 0.001,
    )

    /** One queued envelope as the router sees it. */
    data class Item(
        val id: String,
        val sender: String,
        val recipient: String,
        val copies: Int,
        val receipt: Boolean,
        val expiresAt: Long,
    )

    sealed interface Action {
        /** The peer is the recipient. */
        data object Deliver : Action
        /** Give [copies] of ours to the peer and keep the rest. */
        data class Spray(val copies: Int) : Action
        /** Give our last copy to a better-placed peer; we keep the envelope only to recognise duplicates. */
        data object Handoff : Action
        data object Skip : Action
    }

    private class Entry(var p: Double, var updated: Long)

    private val table = HashMap<String, Entry>()

    val initialCopies: Int get() = config.initialCopies

    /** P(destination) now, with aging applied. */
    @Synchronized
    fun predictability(destination: String): Double = aged(destination)?.p ?: 0.0

    /** A direct, authenticated session with [peer] happened. */
    @Synchronized
    fun encountered(peer: String) {
        val entry = aged(peer)
        val old = entry?.p ?: 0.0
        put(peer, old + (1 - old) * config.pInit)
    }

    /**
     * [peer] reported its predictabilities. Raises ours transitively; never lowers them, and never
     * learns about ourselves or about the peer through the peer itself.
     */
    @Synchronized
    fun learn(peer: String, self: String, vector: Map<String, Double>) {
        val viaPeer = aged(peer)?.p ?: return
        vector.entries.take(config.maxVector).forEach { (destination, reported) ->
            if (destination == self || destination == peer || reported.isNaN()) return@forEach
            val bounded = reported.coerceIn(0.0, 1.0)
            val old = aged(destination)?.p ?: 0.0
            val candidate = viaPeer * bounded * config.beta
            if (candidate > old) put(destination, candidate)
        }
    }

    /** Answer to a peer's question: our P for each asked destination we know, at most [Config.maxVector]. */
    @Synchronized
    fun vector(destinations: Collection<String>): Map<String, Double> =
        destinations.asSequence().distinct().take(config.maxVector)
            .mapNotNull { destination -> aged(destination)?.let { destination to it.p } }.toMap()

    /** What to do with [item] in a session with [peer]. [peerP] is null when the peer did not report. */
    fun decide(item: Item, peer: String, peerP: Double?): Action {
        if (peer == item.recipient) return Action.Deliver
        if (peer == item.sender || item.copies <= 0 || peerP == null || item.receipt) return Action.Skip
        val own = predictability(item.recipient)
        return when {
            item.copies > 1 && peerP >= own -> Action.Spray(item.copies / 2)
            item.copies == 1 && peerP > own + config.handoffMargin -> Action.Handoff
            else -> Action.Skip
        }
    }

    /** Send order: what the peer can consume itself first, then receipts, then the soonest to expire. */
    fun order(items: List<Item>, peer: String): List<Item> = items.sortedWith(
        compareByDescending<Item> { it.recipient == peer }
            .thenByDescending { it.receipt }
            .thenBy { it.expiresAt }
            .thenBy { it.id }
    )

    /** Destinations worth asking [peer] about: recipients of envelopes we could still pass on. */
    fun questions(items: List<Item>, peer: String): List<String> =
        items.asSequence().filter { it.copies > 0 && it.recipient != peer && it.sender != peer }
            .map { it.recipient }.distinct().take(config.maxVector).toList()

    @Synchronized
    fun export(): Map<String, Pair<Double, Long>> = table.mapValues { (_, e) -> e.p to e.updated }

    @Synchronized
    fun restore(saved: Map<String, Pair<Double, Long>>) {
        table.clear()
        saved.forEach { (key, value) ->
            val (p, updated) = value
            if (!p.isNaN() && p > 0) table[key] = Entry(p.coerceAtMost(1.0), updated)
        }
        trim()
    }

    private fun aged(key: String): Entry? {
        val entry = table[key] ?: return null
        val now = clock()
        val units = (now - entry.updated) / config.agingUnitMs
        if (units > 0) {
            entry.p *= config.gamma.pow(units.toDouble())
            entry.updated += units * config.agingUnitMs
        }
        if (entry.p < config.floor) {
            table.remove(key)
            return null
        }
        return entry
    }

    private fun put(key: String, p: Double) {
        table[key] = Entry(p.coerceIn(0.0, 1.0), clock())
        trim()
    }

    private fun trim() {
        if (table.size <= config.maxEntries) return
        table.entries.sortedBy { it.value.p }.take(table.size - config.maxEntries).forEach { table.remove(it.key) }
    }
}
