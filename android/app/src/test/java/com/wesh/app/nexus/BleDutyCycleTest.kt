package com.wesh.app.nexus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BleDutyCycleTest {
    private var now = 5_000_000L
    private val cycle = BleDutyCycle({ now })

    /** Advances the clock one second at a time and returns how long the scan stayed in [state]. */
    private fun run(seconds: Int, saver: Boolean = false, urgent: Boolean = false): List<Boolean> =
        (0 until seconds).map { cycle.tick(saver, urgent).also { now += 1_000 } }

    @Test fun scansAsSoonAsTheRadioStarts() {
        assertTrue(cycle.tick(saver = false, urgent = false))
    }

    @Test fun normalRhythmIsEightSecondsOfScanThenTwentyTwoOfRest() {
        val states = run(60)
        assertEquals(8, states.take(30).count { it })
        assertEquals(listOf(true, false), listOf(states[7], states[8]))
        assertTrue(states[30])
    }

    @Test fun queuedMessagesShortenTheRest() {
        val states = run(30, urgent = true)
        assertTrue(states[15])
        assertTrue(states.count { it } >= 16)
    }

    @Test fun energySaverScansRarely() {
        val states = run(240, saver = true)
        assertEquals(10, states.count { it })
        assertFalse(states[60])
    }

    @Test fun energySaverWithQueuedMessagesKeepsTheNormalRhythm() {
        assertEquals(run(60).count { it }, BleDutyCycle({ now }).let { other ->
            (0 until 60).count { other.tick(saver = true, urgent = true).also { now += 1_000 } }
        })
    }

    @Test fun neverStartsMoreScansThanAndroidAllowsIn30Seconds() {
        val tight = BleDutyCycle({ now }, BleDutyCycle.Config(scanMs = 1_000, restMs = 1_000, urgentRestMs = 1_000))
        var starts = 0
        var previous = false
        repeat(30) {
            val state = tight.tick(saver = false, urgent = false)
            if (state && !previous) starts++
            previous = state
            now += 1_000
        }
        assertEquals(4, starts)
    }

    @Test fun aRefusedScanWaitsAFullRestBeforeTryingAgain() {
        assertTrue(cycle.tick(false, false))
        cycle.interrupted()
        now += 21_000
        assertFalse(cycle.tick(false, false))
        now += 1_000
        assertTrue(cycle.tick(false, false))
    }

    @Test fun resetScansAgainRightAway() {
        run(10)
        assertFalse(cycle.tick(false, false))
        cycle.reset()
        assertTrue(cycle.tick(false, false))
    }
}
