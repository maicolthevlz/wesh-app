package com.wesh.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WeshRangePolicyTest {
    private val modern = WeshBleCapabilities(true, true, true)

    @Test fun enablesExtendedScanOnlyWhenSupported() {
        assertTrue(WeshRangePolicy.extendedScan(modern))
        assertTrue(WeshRangePolicy.extendedScan(modern.copy(coded = false)))
        assertFalse(WeshRangePolicy.extendedScan(modern.copy(extended = false)))
    }

    @Test fun prefersRangeWhenSignalWeakens() {
        assertEquals(WeshPhyPreference.CODED_S8, WeshRangePolicy.preferredPhy(modern, -98))
        assertEquals(WeshPhyPreference.CODED_S2, WeshRangePolicy.preferredPhy(modern, -80))
        assertEquals(WeshPhyPreference.ONE_M, WeshRangePolicy.preferredPhy(modern, -70))
        assertEquals(WeshPhyPreference.TWO_M, WeshRangePolicy.preferredPhy(modern, -50))
    }

    @Test fun legacyHardwareNeverRequestsUnsupportedPhy() {
        val old = WeshBleCapabilities(false, false, false)
        for (signal in -120..0) assertEquals(WeshPhyPreference.ONE_M,
            WeshRangePolicy.preferredPhy(old, signal))
        assertEquals(WeshPhyPreference.ONE_M, WeshRangePolicy.preferredPhy(modern.copy(coded = false), -99))
    }

    @Test fun fragmentFollowsNegotiatedMtu() {
        assertEquals(20, WeshRangePolicy.fragment(23))
        assertEquals(20, WeshRangePolicy.fragment(0))
        assertEquals(182, WeshRangePolicy.fragment(185))
        assertEquals(512, WeshRangePolicy.fragment(517))
        assertEquals(512, WeshRangePolicy.fragment(9000))
    }

    @Test fun adapterFallsBackToCodedWhenSignalDrops() {
        val adapter = WeshPhyAdapter(modern)
        assertEquals(null, adapter.sample(-70, 0))
        var now = 0L
        var changed: WeshPhyPreference? = null
        repeat(20) { now += 1_000; changed = adapter.sample(-95, now) ?: changed }
        assertEquals(WeshPhyPreference.CODED_S8, adapter.current)
        assertTrue(changed == WeshPhyPreference.CODED_S2 || changed == WeshPhyPreference.CODED_S8)
    }

    @Test fun adapterNeedsMarginToSpeedUpAndHoldsBetweenChanges() {
        val adapter = WeshPhyAdapter(modern, WeshPhyPreference.ONE_M)
        // -58 dBm qualifies for 2M but not with the 4 dB margin.
        var now = 0L
        repeat(30) { now += 1_000; assertEquals(null, adapter.sample(-58, now)) }
        assertEquals(WeshPhyPreference.ONE_M, adapter.current)
        now += 1_000
        assertEquals(WeshPhyPreference.TWO_M, adapter.sample(-40, now))
        // Within the hold time a sudden drop does not change the PHY.
        assertEquals(null, adapter.sample(-100, now + 1_000))
        assertEquals(WeshPhyPreference.TWO_M, adapter.current)
    }

    @Test fun adapterNeverFlapsOnNoisySignalNearThreshold() {
        val adapter = WeshPhyAdapter(modern)
        var changes = 0
        var now = 0L
        repeat(600) { step ->
            now += 1_000
            if (adapter.sample(if (step % 2 == 0) -71 else -75, now) != null) changes++
        }
        assertTrue("changes=$changes", changes <= 1)
    }

    @Test fun adapterRespectsHardware() {
        val old = WeshPhyAdapter(WeshBleCapabilities(false, false, false))
        var now = 0L
        repeat(20) { now += 20_000; assertEquals(null, old.sample(if (it % 2 == 0) -100 else -30, now)) }
        assertEquals(WeshPhyPreference.ONE_M, old.current)
        assertEquals(null, old.sample(99, now))
    }
}
