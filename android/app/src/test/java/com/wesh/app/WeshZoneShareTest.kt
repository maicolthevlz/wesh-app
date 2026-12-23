package com.wesh.app

import org.junit.Assert.*
import org.junit.Test

class WeshZoneShareTest {
    @Test fun roundTripsMultilineAndMissingNotes() {
        for (notes in listOf("", "Primera línea\n🔥 Segunda\n")) {
            val zone = WeshZoneSnapshot("Calle de Ceniza", notes)
            assertEquals(zone, WeshZoneShare.decode(WeshZoneShare.encode(zone)))
        }
    }

    @Test fun rejectsInvalidNamesAndWireVersions() {
        assertNull(WeshZoneShare.decode("WESH-ZONE/2\nZona\n"))
        assertNull(WeshZoneShare.decode("WESH-ZONE/1\n\nnota"))
        assertNull(WeshZoneShare.decode("WESH-ZONE/1\nTab\tzone\nnota"))
        assertNull(WeshZoneShare.decode("WESH-ZONE/1\n${"a".repeat(61)}\n"))
    }

    @Test fun boundsTheUtf8Envelope() {
        val overhead = "WESH-ZONE/1\nZona\n".encodeToByteArray().size
        val allowed = WeshZoneSnapshot("Zona", "ó".repeat((4096 - overhead) / 2))
        assertEquals(allowed, WeshZoneShare.decode(WeshZoneShare.encode(allowed)))
        assertThrows(IllegalArgumentException::class.java) {
            WeshZoneShare.encode(allowed.copy(notes = allowed.notes + "🔥"))
        }
    }

    @Test fun isolatesImportIdentityBySenderAndMessage() {
        val first = WeshZoneShare.importedId("peer-a", "message-a")
        assertEquals(first, WeshZoneShare.importedId("peer-a", "message-a"))
        assertNotEquals(first, WeshZoneShare.importedId("peer-b", "message-a"))
        assertNotEquals(first, WeshZoneShare.importedId("peer-a", "message-b"))
    }
}
