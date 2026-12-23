package com.wesh.app.nexus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CourierStatusTest {
    private val sent = 1_000_000L

    private fun of(delivered: Boolean = false, now: Long = sent, carriers: Int = 0, searching: Boolean = false, blocked: Boolean = false) =
        CourierStatus.of(delivered, sent, now, carriers, searching, blocked)

    @Test fun aNewMessageIsSaved() = assertEquals(CourierStatus.SAVED, of())

    @Test fun showsSearchingWhileWeshLooksForPeople() = assertEquals(CourierStatus.SEARCHING, of(searching = true))

    @Test fun anIntermediaryCopyIsInTransitNeverDelivered() {
        assertEquals(CourierStatus.IN_TRANSIT, of(carriers = 1))
        assertEquals(CourierStatus.IN_TRANSIT, of(carriers = 30, searching = true))
    }

    @Test fun onlyTheRecipientsReceiptDelivers() = assertEquals(CourierStatus.DELIVERED, of(delivered = true, carriers = 2))

    @Test fun aReceiptWinsEvenAfterTheLifetime() =
        assertEquals(CourierStatus.DELIVERED, of(delivered = true, now = sent + CourierStatus.TTL_MS * 2))

    @Test fun unconfirmedMessagesExpireAfterSevenDays() {
        assertEquals(CourierStatus.IN_TRANSIT, of(carriers = 1, now = sent + CourierStatus.TTL_MS - 1))
        assertEquals(CourierStatus.EXPIRED, of(carriers = 1, now = sent + CourierStatus.TTL_MS))
        assertTrue(CourierStatus.expired(sent, sent + CourierStatus.TTL_MS))
        assertFalse(CourierStatus.expired(sent, sent + CourierStatus.TTL_MS - 1))
    }

    @Test fun blockingTheRecipientMeansNotDelivered() = assertEquals(CourierStatus.NOT_DELIVERED, of(blocked = true, carriers = 1))

    @Test fun codesAreStableForTheInterface() {
        assertEquals(listOf("saved", "searching", "in_transit", "delivered", "expired", "not_delivered"),
            CourierStatus.entries.map { it.code })
    }
}
