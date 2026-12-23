package com.wesh.app.nexus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceRegistryTest {
    private var now = 1_000_000L
    private val registry = DeviceRegistry({ now }, ttlMs = 30_000, maxPeople = 3)
    private val secret = ByteArray(32) { 7 }
    private val fp = "c".repeat(64)

    private fun advert(secret: ByteArray, flags: Int = 0) = PresenceBeacon.advert(secret, now, flags)

    @Test fun samePersonOnThreeTransportsIsOneEntry() {
        val beacon = advert(ByteArray(32) { 3 }, PresenceBeacon.FLAG_OPEN_TO_INTRODUCTIONS)
        val a = registry.observe(NexusSighting(NexusTransport.BLE_GATT, "ble-1", beacon, now, -60))
        val b = registry.observe(NexusSighting(NexusTransport.LAN, "svc-1", beacon, now))
        val c = registry.observe(NexusSighting(NexusTransport.WIFI_DIRECT, "p2p-1", beacon, now))
        assertEquals(a, b); assertEquals(b, c)
        val person = registry.people().single()
        assertEquals(setOf(NexusTransport.BLE_GATT, NexusTransport.LAN, NexusTransport.WIFI_DIRECT), person.transports)
        assertFalse(person.contact)
        assertTrue(person.openToIntroductions)
    }

    @Test fun verifiedContactIsRecognisedAndListedFirst() {
        registry.setContacts(listOf(DeviceRegistry.Contact(fp, "Luna", false)), mapOf(fp to secret))
        registry.observe(NexusSighting(NexusTransport.BLE_GATT, "stranger", advert(ByteArray(32) { 4 }), now, -40))
        val key = registry.observe(NexusSighting(NexusTransport.BLE_GATT, "luna", advert(secret), now, -90))
        assertEquals(DeviceRegistry.contactKey(fp), key)
        val first = registry.people().first()
        assertEquals("Luna", first.alias)
        assertTrue(first.contact)
    }

    @Test fun rotatedBeaconOnSameEndpointMergesInsteadOfDuplicating() {
        val stranger = ByteArray(32) { 5 }
        registry.observe(NexusSighting(NexusTransport.BLE_GATT, "dev", advert(stranger), now))
        now += PresenceBeacon.EPOCH_MS
        registry.observe(NexusSighting(NexusTransport.BLE_GATT, "dev", advert(stranger), now))
        assertEquals(1, registry.people().size)
    }

    @Test fun authenticatedSessionBindsEndpointToContact() {
        registry.setContacts(listOf(DeviceRegistry.Contact(fp, "Sol", false)), emptyMap())
        registry.observe(NexusSighting(NexusTransport.WIFI_DIRECT, "legacy", null, now))
        registry.bind(NexusTransport.WIFI_DIRECT, "legacy", fp)
        val key = registry.observe(NexusSighting(NexusTransport.WIFI_DIRECT, "legacy", null, now))
        assertEquals(DeviceRegistry.contactKey(fp), key)
        assertEquals(1, registry.people().size)
        assertEquals("Sol", registry.people().single().alias)
    }

    @Test fun staleSightingsAreDroppedAndCapIsEnforced() {
        repeat(3) { registry.observe(NexusSighting(NexusTransport.BLE_GATT, "d$it", null, now)) }
        assertNull(registry.observe(NexusSighting(NexusTransport.BLE_GATT, "d3", null, now)))
        now += 30_001
        assertEquals(3, registry.prune().size)
        assertTrue(registry.people().isEmpty())
        registry.observe(NexusSighting(NexusTransport.BLE_GATT, "d3", null, now))
        assertEquals(1, registry.people().size)
    }
}
