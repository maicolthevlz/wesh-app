package com.wesh.app.nexus

/**
 * Background Bluetooth duty cycle for Always On 2.0 (WESH NEXT Block B).
 *
 * With WESH closed the phone cannot scan all the time: it costs battery, and Android throttles
 * an app that starts more than five scans in 30 seconds. So the background radio scans in short
 * windows and rests in between. The rest is shorter while a contact has queued messages
 * ([urgent]), and much longer with energy saver on. Energy saver plus queued messages falls back
 * to the normal rhythm, so a waiting message is never starved but saver mode still costs less
 * than urgency alone.
 *
 * Advertising is not cycled: a low-power advertisement is cheap, and it is how contacts find us.
 *
 * Pure logic: the clock is injected, so the policy is tested on the JVM.
 */
class BleDutyCycle(
    private val clock: () -> Long,
    private val config: Config = Config(),
) {
    data class Config(
        val scanMs: Long = 8_000,
        val restMs: Long = 22_000,
        val urgentRestMs: Long = 7_000,
        val saverScanMs: Long = 5_000,
        val saverRestMs: Long = 115_000,
        /** Android allows 5 scan starts per 30 s per app; stay one below. */
        val maxStarts: Int = 4,
        val startWindowMs: Long = 30_000,
    )

    var scanning = false
        private set
    private var phaseStart = Long.MIN_VALUE
    private val starts = ArrayDeque<Long>()

    /** Called on every radio tick. Returns whether the scan should be running now. */
    fun tick(saver: Boolean, urgent: Boolean): Boolean {
        val now = clock()
        val (scan, rest) = windows(saver, urgent)
        if (scanning) {
            if (now - phaseStart >= scan) {
                scanning = false
                phaseStart = now
            }
        } else if (phaseStart == Long.MIN_VALUE || now - phaseStart >= rest) {
            while (starts.isNotEmpty() && now - starts.first() >= config.startWindowMs) starts.removeFirst()
            if (starts.size < config.maxStarts) {
                scanning = true
                phaseStart = now
                starts.addLast(now)
            }
        }
        return scanning
    }

    /** Android refused or stopped the scan: rest a full window before trying again. */
    fun interrupted() {
        scanning = false
        phaseStart = clock()
    }

    /** Forget the rhythm, for example after the app hands the radio back. Start history stays. */
    fun reset() {
        scanning = false
        phaseStart = Long.MIN_VALUE
    }

    private fun windows(saver: Boolean, urgent: Boolean): Pair<Long, Long> = when {
        saver && urgent -> config.scanMs to config.restMs
        saver -> config.saverScanMs to config.saverRestMs
        urgent -> config.scanMs to config.urgentRestMs
        else -> config.scanMs to config.restMs
    }
}
