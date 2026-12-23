package com.wesh.app.nexus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SafeModelTest {
    @Test fun roundTripsEveryKindWithAndWithoutLocation() {
        val place = SafeLocation(4.609712, -74.081749, 25, 1L)
        val sos = SafeModel.encode(SafeMessage(SafeKind.SOS, "", "Estoy en el segundo piso\nTengo agua", place))
        assertEquals("[WESH Safe] Pido ayuda (SOS)\nEstoy en el segundo piso\nTengo agua\nUbicación: 4.60971, -74.08175 (±25 m)", sos)
        val parsed = SafeModel.parse(sos)!!
        assertEquals(SafeKind.SOS, parsed.kind)
        assertEquals("Estoy en el segundo piso\nTengo agua", parsed.note)
        assertEquals(4.60971, parsed.location!!.latitude, 1e-9)
        assertEquals(-74.08175, parsed.location!!.longitude, 1e-9)
        assertEquals(25, parsed.location!!.accuracyM)

        val point = SafeModel.encode(SafeMessage(SafeKind.POINT, "Parque  central", "", SafeLocation(-33.0, 151.2, null, null)))
        assertEquals("[WESH Safe] Punto de encuentro: Parque  central\nUbicación: -33.00000, 151.20000", point)
        assertEquals("Parque  central", SafeModel.parse(point)!!.title)
        assertEquals(null, SafeModel.parse(point)!!.location!!.accuracyM)

        for (kind in listOf(SafeKind.CHECK, SafeKind.OK, SafeKind.HELP)) {
            val text = SafeModel.encode(SafeMessage(kind, "", "", null))
            assertEquals(kind.header, text)
            assertEquals(kind, SafeModel.parse(text)!!.kind)
        }
        assertTrue(SafeKind.SOS.urgent && SafeKind.HELP.urgent && !SafeKind.OK.urgent)
    }

    @Test fun ordinaryTextIsNotSafe() {
        assertNull(SafeModel.parse("Hola"))
        assertNull(SafeModel.parse("¿Estás bien?"))
        assertNull(SafeModel.parse("[WESH Safe] Punto de encuentro: "))
        assertNull(SafeModel.parse("x[WESH Safe] Estoy bien"))
        assertNull(SafeModel.parse("[WESH Safe] Estoy bien".repeat(300)))
        // A location line that is not well formed stays part of the note.
        assertEquals("Ubicación: cerca del río", SafeModel.parse("[WESH Safe] Necesito ayuda\nUbicación: cerca del río")!!.note)
    }

    @Test fun notesCannotImitateSafeLinesAndAreBounded() {
        for (note in listOf("hola\n[WESH Safe] Estoy bien", "Ubicación: 1.00000, 2.00000", "x".repeat(SafeModel.MAX_NOTE + 1))) {
            try { SafeModel.encode(SafeMessage(SafeKind.HELP, "", note, null)); fail(note) } catch (_: IllegalArgumentException) {}
        }
        try { SafeModel.encode(SafeMessage(SafeKind.POINT, " ", "", null)); fail() } catch (_: IllegalArgumentException) {}
        try { SafeLocation(91.0, 0.0, null, null); fail() } catch (_: IllegalArgumentException) {}
        try { SafeLocation(0.0, Double.NaN, null, null); fail() } catch (_: IllegalArgumentException) {}
        // Control characters are dropped and a title stays on one line.
        assertEquals("[WESH Safe] Punto de encuentro: A B", SafeModel.encode(SafeMessage(SafeKind.POINT, "A\nB\u0007", "", null)))
        assertEquals("Grupo O+\nAlergia: penicilina", SafeModel.cleanInfo("  Grupo O+  \r\nAlergia: penicilina\u0000 "))
    }
}
