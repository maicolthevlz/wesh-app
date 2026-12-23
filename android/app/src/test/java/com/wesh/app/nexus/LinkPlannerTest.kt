package com.wesh.app.nexus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkPlannerTest {
    private var now = 0L
    private val planner = LinkPlanner({ now })
    private val all = NexusTransport.entries.toSet()

    private fun person(vararg seen: Pair<NexusTransport, Int?>) = DeviceRegistry.Person(
        "p:0011223344556677", null, null, false, false, true, false, 0, 0,
        seen.associate { (transport, rssi) -> transport to DeviceRegistry.TransportSighting(transport, transport.name, 0, rssi, true) }
    )

    @Test fun bulkPrefersWifiTextPrefersCheapEnoughRadio() {
        val p = person(NexusTransport.BLE_L2CAP to -55, NexusTransport.WIFI_DIRECT to null)
        assertEquals(NexusTransport.WIFI_DIRECT, planner.plan(p, LinkPlanner.Context(NexusPurpose.BULK, available = all)).primary)
        assertEquals(NexusTransport.BLE_L2CAP, planner.plan(p, LinkPlanner.Context(NexusPurpose.TEXT, energySaver = true, available = all)).primary)
    }

    @Test fun lanBeatsBleForTextWhenBothAreGood() {
        val p = person(NexusTransport.BLE_GATT to -60, NexusTransport.LAN to null)
        val plan = planner.plan(p, LinkPlanner.Context(available = all))
        assertEquals(NexusTransport.LAN, plan.primary)
        assertEquals(listOf(NexusTransport.BLE_GATT), plan.fallbacks)
    }

    @Test fun onlyAvailableDataTransportsArePlanned() {
        val p = person(NexusTransport.QR to null, NexusTransport.NFC to null, NexusTransport.LAN to null)
        assertNull(planner.plan(p, LinkPlanner.Context(available = all - NexusTransport.LAN)).primary)
        assertEquals(NexusTransport.LAN, planner.plan(p, LinkPlanner.Context(available = all)).primary)
    }

    @Test fun failuresCoolDownWithBackoffButLastResortStaysUsable() {
        val p = person(NexusTransport.LAN to null, NexusTransport.BLE_GATT to -70)
        val ctx = LinkPlanner.Context(available = all)
        planner.reportFailure(p.key, NexusTransport.LAN)
        assertEquals(listOf(NexusTransport.BLE_GATT), planner.plan(p, ctx).ordered)
        now += 5_001
        assertTrue(NexusTransport.LAN in planner.plan(p, ctx).ordered)
        planner.reportFailure(p.key, NexusTransport.LAN)
        planner.reportFailure(p.key, NexusTransport.BLE_GATT)
        assertTrue(planner.coolingDown(p.key, NexusTransport.LAN))
        assertTrue(planner.plan(p, ctx).primary != null)
    }

    @Test fun authenticatedLinkIsKeptUnlessClearlyWorseOrDegraded() {
        val p = person(NexusTransport.BLE_L2CAP to -50, NexusTransport.LAN to null)
        val ctx = LinkPlanner.Context(available = all)
        val kept = planner.plan(p, ctx, current = NexusTransport.BLE_L2CAP)
        assertTrue(kept.keepCurrent)
        assertEquals(NexusTransport.BLE_L2CAP, kept.primary)
        planner.report(p.key, NexusLinkReport(NexusTransport.BLE_L2CAP, lossPercent = 30))
        val moved = planner.plan(p, ctx, current = NexusTransport.BLE_L2CAP)
        assertFalse(moved.keepCurrent)
        assertEquals(NexusTransport.LAN, moved.primary)
    }

    @Test fun exclusiveWifiModesAreNotForcedTogether() {
        val p = person(NexusTransport.WIFI_DIRECT to null, NexusTransport.BLE_GATT to -60)
        val busy = LinkPlanner.Context(NexusPurpose.BULK, available = all, busyExclusiveWifi = NexusTransport.WIFI_AWARE)
        assertEquals(NexusTransport.BLE_GATT, planner.plan(p, busy).primary)
        assertEquals(NexusTransport.WIFI_DIRECT, planner.plan(p, busy.copy(wifiConcurrency = true)).primary)
    }
}
