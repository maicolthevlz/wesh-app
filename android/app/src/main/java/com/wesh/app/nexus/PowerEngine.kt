package com.wesh.app.nexus

/**
 * WESH Power Engine (WESH NEXT §22) and Station (Block F).
 *
 * The person picks one of three plain preferences; WESH adapts the background radio, the session
 * rotation and the tick rhythm to it and to the battery, the charger, the temperature and the
 * system battery saver. Two extra choices need the person's prior consent:
 * - WESH Zero: with critical battery and no charger, stop looking for people unless a message is
 *   waiting, and close idle sessions.
 * - Station: an old phone on a charger becomes a dedicated node with maximum connectivity. Off the
 *   charger it falls back to the person's preference.
 *
 * Pure logic, tested on the JVM.
 */
enum class PowerPreference(val code: String) {
    AUTO("auto"), SAVER("saver"), MAX("max");

    companion object {
        fun of(code: String?): PowerPreference = entries.firstOrNull { it.code == code } ?: AUTO
    }
}

/** What the phone reports. [level] is 0 to 100, or -1 when unknown. */
data class PowerReading(val level: Int, val charging: Boolean, val temperatureC: Float?, val systemSaver: Boolean)

enum class PowerMode(val code: String) { NORMAL("normal"), SAVER("saver"), MAX("max"), STATION("station"), ZERO("zero") }

/** Why the mode is what it is, so the screen can say it in plain words. */
enum class PowerReason(val code: String) {
    CHOSEN("chosen"), SYSTEM_SAVER("system_saver"), LOW_BATTERY("low_battery"), HOT("hot"),
    CRITICAL("critical"), CHARGING("charging"), PROTECT("protect")
}

data class PowerPlan(
    val mode: PowerMode,
    val reason: PowerReason,
    /** Longer scan rests, longer sync intervals, idle sessions closed. */
    val saver: Boolean,
    /** Scan at the short "urgent" rhythm even with nothing queued. */
    val eager: Boolean,
    /** Whether the background radio may look for people with nothing queued. */
    val idleScan: Boolean,
    /** How often the background service re-plans, in milliseconds. */
    val tickMs: Long,
)

object PowerEngine {
    const val LOW_LEVEL = 20
    const val ZERO_LEVEL = 10
    /** Below this, Maximum connectivity without a charger protects the battery instead. */
    const val MAX_FLOOR = 30
    const val HOT_C = 42f

    fun plan(preference: PowerPreference, reading: PowerReading, zeroAllowed: Boolean, station: Boolean): PowerPlan {
        val known = reading.level in 0..100
        val hot = reading.temperatureC != null && reading.temperatureC >= HOT_C
        if (zeroAllowed && !reading.charging && known && reading.level <= ZERO_LEVEL)
            return PowerPlan(PowerMode.ZERO, PowerReason.CRITICAL, saver = true, eager = false, idleScan = false, tickMs = 60_000)
        // Heat always wins over speed: a hot phone slows down even on a charger.
        if (hot) return saver(PowerReason.HOT)
        if (station && reading.charging) return max(PowerMode.STATION, PowerReason.CHARGING)
        return when (preference) {
            PowerPreference.SAVER -> saver(PowerReason.CHOSEN)
            PowerPreference.MAX -> when {
                reading.charging || !known || reading.level > MAX_FLOOR -> max(PowerMode.MAX, PowerReason.CHOSEN)
                else -> normal(PowerReason.PROTECT)
            }
            PowerPreference.AUTO -> when {
                reading.systemSaver -> saver(PowerReason.SYSTEM_SAVER)
                !reading.charging && known && reading.level <= LOW_LEVEL -> saver(PowerReason.LOW_BATTERY)
                else -> normal(PowerReason.CHOSEN)
            }
        }
    }

    private fun saver(reason: PowerReason) = PowerPlan(PowerMode.SAVER, reason, saver = true, eager = false, idleScan = true, tickMs = 15_000)
    private fun normal(reason: PowerReason) = PowerPlan(PowerMode.NORMAL, reason, saver = false, eager = false, idleScan = true, tickMs = 5_000)
    private fun max(mode: PowerMode, reason: PowerReason) = PowerPlan(mode, reason, saver = false, eager = true, idleScan = true, tickMs = 3_000)
}
