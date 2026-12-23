package com.wesh.app.nexus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EverywhereSyncTest {
    private val id = "0f8fad5b-d9cb-469f-a165-70867728950e"

    @Test fun messagesRoundTripWithMultilineText() {
        for (message in listOf(
            EverywhereMessage.Note(id, 1_700_000_000_000, "Compras\n- arepas\n- café"),
            EverywhereMessage.NoteRemoved(id, 1_700_000_000_001),
            EverywhereMessage.Clipboard("línea 1\nlínea 2")
        )) assertEquals(message, EverywhereSync.parse(EverywhereSync.encode(message)))
        assertTrue(EverywhereSync.encode(EverywhereMessage.Note(id, 5, "x")).startsWith("[WESH Everywhere] Nota\n"))
    }

    @Test fun ordinaryTextAndBrokenMessagesAreIgnored() {
        assertNull(EverywhereSync.parse("Hola"))
        assertNull(EverywhereSync.parse("[WESH Everywhere] Nota\nno-es-id\nCambio: 5\ntexto"))
        assertNull(EverywhereSync.parse("[WESH Everywhere] Nota\n$id\nCambio: -5\ntexto"))
        assertNull(EverywhereSync.parse("[WESH Everywhere] Nota\n$id\nCambio: 5\n   "))
        assertNull(EverywhereSync.parse("[WESH Everywhere] Nota\n$id\nCambio: 5\n" + "x".repeat(3801)))
        assertNull(EverywhereSync.parse("[WESH Everywhere] Portapapeles"))
    }

    @Test fun lastChangeWinsTheSameWayOnBothDevices() {
        val now = 1_700_000_000_000
        val a = NoteVersion(now, "a".repeat(64), false)
        val b = NoteVersion(now, "b".repeat(64), false)
        assertTrue(EverywhereSync.wins(a, null, now))
        assertTrue(EverywhereSync.wins(NoteVersion(now + 1, "a".repeat(64), false), b, now))
        assertFalse(EverywhereSync.wins(NoteVersion(now - 1, "z".repeat(64), false), a, now))
        // Same moment: both devices pick b.
        assertTrue(EverywhereSync.wins(b, a, now))
        assertFalse(EverywhereSync.wins(a, b, now))
        // A clock far in the future doesn't freeze a note forever.
        assertFalse(EverywhereSync.wins(NoteVersion(now + 2 * 86_400_000L, "a".repeat(64), false), b, now))
    }

    @Test fun titlesUseTheFirstLine() {
        assertEquals("Compras", EverywhereSync.title("\n  Compras \nresto"))
        assertEquals("Nota", EverywhereSync.title("   "))
        assertEquals(80, EverywhereSync.title("x".repeat(200)).length)
    }
}
