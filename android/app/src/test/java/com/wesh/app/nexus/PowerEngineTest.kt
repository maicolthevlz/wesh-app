package com.wesh.app.nexus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerEngineTest {
    private fun reading(level: Int = 80, charging: Boolean = false, temp: Float? = 30f, saver: Boolean = false) =
        PowerReading(level, charging, temp, saver)

    @Test fun automaticFollowsTheSystemSaverAndLowBattery() {
        assertEquals(PowerMode.NORMAL, PowerEngine.plan(PowerPreference.AUTO, reading(), false, false).mode)
        PowerEngine.plan(PowerPreference.AUTO, reading(saver = true), false, false).let {
            assertEquals(PowerMode.SAVER, it.mode); assertEquals(PowerReason.SYSTEM_SAVER, it.reason); assertTrue(it.saver)
        }
        assertEquals(PowerReason.LOW_BATTERY, PowerEngine.plan(PowerPreference.AUTO, reading(level = 20), false, false).reason)
        assertEquals(PowerMode.NORMAL, PowerEngine.plan(PowerPreference.AUTO, reading(level = 20, charging = true), false, false).mode)
        assertEquals(PowerMode.NORMAL, PowerEngine.plan(PowerPreference.AUTO, reading(level = -1), false, false).mode)
    }

    @Test fun maximumProtectsALowBatteryAndHeatWinsOverEverything() {
        PowerEngine.plan(PowerPreference.MAX, reading(level = 31), false, false).let { assertEquals(PowerMode.MAX, it.mode); assertTrue(it.eager) }
        PowerEngine.plan(PowerPreference.MAX, reading(level = 30), false, false).let { assertEquals(PowerMode.NORMAL, it.mode); assertEquals(PowerReason.PROTECT, it.reason) }
        assertEquals(PowerMode.MAX, PowerEngine.plan(PowerPreference.MAX, reading(level = 5, charging = true), false, false).mode)
        PowerEngine.plan(PowerPreference.MAX, reading(charging = true, temp = 43f), false, true).let { assertEquals(PowerMode.SAVER, it.mode); assertEquals(PowerReason.HOT, it.reason) }
        assertEquals(PowerMode.SAVER, PowerEngine.plan(PowerPreference.SAVER, reading(charging = true), false, false).mode)
    }

    @Test fun zeroNeedsConsentACriticalBatteryAndNoCharger() {
        assertEquals(PowerMode.SAVER, PowerEngine.plan(PowerPreference.AUTO, reading(level = 10), false, false).mode)
        PowerEngine.plan(PowerPreference.MAX, reading(level = 10), true, true).let {
            assertEquals(PowerMode.ZERO, it.mode); assertFalse(it.idleScan); assertTrue(it.saver)
        }
        assertEquals(PowerMode.SAVER, PowerEngine.plan(PowerPreference.AUTO, reading(level = 11), true, false).mode)
        assertEquals(PowerMode.STATION, PowerEngine.plan(PowerPreference.AUTO, reading(level = 10, charging = true), true, true).mode)
        assertEquals(PowerMode.NORMAL, PowerEngine.plan(PowerPreference.AUTO, reading(level = -1), true, false).mode)
    }

    @Test fun stationIsMaximumOnlyOnACharger() {
        PowerEngine.plan(PowerPreference.SAVER, reading(charging = true), false, true).let {
            assertEquals(PowerMode.STATION, it.mode); assertTrue(it.eager); assertEquals(PowerReason.CHARGING, it.reason)
        }
        assertEquals(PowerMode.SAVER, PowerEngine.plan(PowerPreference.SAVER, reading(charging = false), false, true).mode)
        assertEquals(PowerPreference.AUTO, PowerPreference.of("nonsense"))
        assertEquals(PowerPreference.MAX, PowerPreference.of("max"))
    }
}
