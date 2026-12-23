package com.wesh.app

internal data class WeshBleCapabilities(val coded: Boolean, val twoM: Boolean, val extended: Boolean)

internal enum class WeshPhyPreference { ONE_M, TWO_M, CODED_S2, CODED_S8 }

internal object WeshRangePolicy {
    /** ATT MTU requested for chat links. The usable payload is MTU minus the 3-byte ATT header. */
    const val REQUESTED_MTU = 517
    const val MIN_FRAGMENT = 20
    const val MAX_FRAGMENT = 512

    fun fragment(mtu: Int): Int = (mtu - 3).coerceIn(MIN_FRAGMENT, MAX_FRAGMENT)

    fun extendedScan(capabilities: WeshBleCapabilities) = capabilities.extended

    fun preferredPhy(capabilities: WeshBleCapabilities, rssi: Int): WeshPhyPreference = when {
        capabilities.coded && rssi <= -85 -> WeshPhyPreference.CODED_S8
        capabilities.coded && rssi <= -73 -> WeshPhyPreference.CODED_S2
        capabilities.twoM && rssi >= -60 -> WeshPhyPreference.TWO_M
        else -> WeshPhyPreference.ONE_M
    }
}

/**
 * Chooses the PHY of a live chat link from smoothed RSSI. It moves to a more robust PHY as soon as the
 * smoothed signal asks for it, and back to a faster one only when the signal clears the threshold by
 * [margin] dB, never more often than every [holdMs].
 */
internal class WeshPhyAdapter(
    private val capabilities: WeshBleCapabilities,
    initial: WeshPhyPreference = WeshPhyPreference.ONE_M,
    private val margin: Int = 4,
    private val holdMs: Long = 10_000,
    private val alpha: Double = 0.3
) {
    var current: WeshPhyPreference = initial
        private set
    var smoothed: Double? = null
        private set
    private var changedAt: Long? = null

    fun sample(rssi: Int, now: Long): WeshPhyPreference? {
        if (rssi !in -127..20) return null
        val signal = smoothed?.let { it + alpha * (rssi - it) } ?: rssi.toDouble()
        smoothed = signal
        if (changedAt?.let { now - it < holdMs } == true) return null
        val robust = WeshRangePolicy.preferredPhy(capabilities, signal.toInt())
        val faster = WeshRangePolicy.preferredPhy(capabilities, (signal - margin).toInt())
        val next = when {
            rank(robust) < rank(current) -> robust
            rank(faster) > rank(current) -> faster
            else -> return null
        }
        return change(next, now)
    }

    private fun change(next: WeshPhyPreference, now: Long): WeshPhyPreference {
        current = next
        changedAt = now
        return next
    }

    private fun rank(value: WeshPhyPreference) = when (value) {
        WeshPhyPreference.CODED_S8 -> 0
        WeshPhyPreference.CODED_S2 -> 1
        WeshPhyPreference.ONE_M -> 2
        WeshPhyPreference.TWO_M -> 3
    }
}
