package com.wesh.app.nexus

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Nexus 2.0 link planner.
 *
 * Picks the transport to reach one person and orders the fallbacks. The user never chooses a
 * protocol: availability, observed quality, energy, recent failures and radio conflicts decide.
 * Rules, in order:
 *  1. Only transports the person was seen on, that carry data and whose adapter is available.
 *  2. Transports in failure cooldown are skipped while any alternative exists.
 *  3. Only one exclusive Wi-Fi mode (Direct, Aware, hotspot) unless the device supports concurrency.
 *  4. An authenticated link is kept unless it degraded or a candidate is clearly better (hysteresis).
 */
class LinkPlanner(
    private val clock: () -> Long,
    private val switchMargin: Double = 1.35,
    private val baseCooldownMs: Long = 5_000,
    private val maxCooldownMs: Long = 300_000
) {
    data class Context(
        val purpose: NexusPurpose = NexusPurpose.TEXT,
        val energySaver: Boolean = false,
        val available: Set<NexusTransport>,
        /** Exclusive Wi-Fi mode already in use for another person, if any. */
        val busyExclusiveWifi: NexusTransport? = null,
        val wifiConcurrency: Boolean = false
    )

    data class Plan(val primary: NexusTransport?, val fallbacks: List<NexusTransport>, val keepCurrent: Boolean) {
        val ordered get() = listOfNotNull(primary) + fallbacks
    }

    private class Stats {
        var failures = 0
        var cooldownUntil = 0L
        var kbps: Int? = null
        var latencyMs: Int? = null
        var lossPercent: Int? = null
    }

    private val stats = hashMapOf<Pair<String, NexusTransport>, Stats>()

    @Synchronized
    fun reportFailure(person: String, transport: NexusTransport) {
        val entry = stats.getOrPut(person to transport, ::Stats)
        entry.failures = min(entry.failures + 1, 16)
        val delay = min(maxCooldownMs, baseCooldownMs shl (entry.failures - 1))
        entry.cooldownUntil = clock() + delay
    }

    @Synchronized
    fun reportSuccess(person: String, transport: NexusTransport) {
        stats.getOrPut(person to transport, ::Stats).apply { failures = 0; cooldownUntil = 0 }
    }

    @Synchronized
    fun report(person: String, report: NexusLinkReport) {
        stats.getOrPut(person to report.transport, ::Stats).apply {
            report.throughputKbps?.let { kbps = it }
            report.latencyMs?.let { latencyMs = it }
            report.lossPercent?.let { lossPercent = it.coerceIn(0, 100) }
        }
    }

    @Synchronized
    fun coolingDown(person: String, transport: NexusTransport) = (stats[person to transport]?.cooldownUntil ?: 0) > clock()

    /**
     * @param current transport of the authenticated session with this person, if any.
     */
    @Synchronized
    fun plan(person: DeviceRegistry.Person, context: Context, current: NexusTransport? = null): Plan {
        val now = clock()
        val seen = person.sightings.values.filter { it.connectable }.map { it.transport }.toSet()
        val candidates = seen.filter { it.carriesData && it in context.available }.filter { transport ->
            context.wifiConcurrency || transport !in NexusTransport.WIFI_EXCLUSIVE ||
                context.busyExclusiveWifi == null || context.busyExclusiveWifi == transport
        }
        val ready = candidates.filter { (stats[person.key to it]?.cooldownUntil ?: 0) <= now }
        val pool = ready.ifEmpty { candidates }
        val ranked = pool.sortedByDescending { score(person, it, context) }
        if (current != null && current in pool && !degraded(person.key, current)) {
            val best = ranked.first()
            val keep = best == current || score(person, best, context) < score(person, current, context) * switchMargin
            if (keep) return Plan(current, ranked - current, keepCurrent = true)
        }
        return Plan(ranked.firstOrNull(), ranked.drop(1), keepCurrent = false)
    }

    private fun degraded(person: String, transport: NexusTransport) =
        (stats[person to transport]?.lossPercent ?: 0) >= 20

    internal fun score(person: DeviceRegistry.Person, transport: NexusTransport, context: Context): Double {
        val observed = stats[person.key to transport]
        val kbps = (observed?.kbps ?: transport.priorKbps).coerceAtLeast(1)
        val latency = (observed?.latencyMs ?: transport.priorLatencyMs).coerceAtLeast(1)
        val loss = (observed?.lossPercent ?: 0) / 100.0
        val needed = when (context.purpose) {
            NexusPurpose.PRESENCE -> 1
            NexusPurpose.TEXT -> 8
            NexusPurpose.VOICE -> 48
            NexusPurpose.BULK -> 20_000
        }
        // Capacity saturates once the purpose is served, so text does not chase Wi-Fi throughput.
        val capacity = min(1.0, ln(1.0 + kbps) / ln(1.0 + needed))
        val responsiveness = 1.0 / (1.0 + latency / if (context.purpose == NexusPurpose.VOICE) 40.0 else 400.0)
        val energyWeight = if (context.energySaver) 0.30 else 0.12
        val energy = (1.0 - energyWeight * (transport.energy - 1)).coerceAtLeast(0.1)
        val rssi = person.sightings[transport]?.rssi
        val signal = if (rssi == null) 1.0 else max(0.35, min(1.0, (rssi + 100) / 40.0))
        val reliability = 1.0 / (1.0 + 0.5 * (observed?.failures ?: 0))
        return capacity * (0.6 + 0.4 * responsiveness) * energy * signal * reliability * (1.0 - loss)
    }
}
