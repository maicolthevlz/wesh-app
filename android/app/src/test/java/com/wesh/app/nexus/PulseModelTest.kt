package com.wesh.app.nexus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PulseModelTest {
    private fun status(enabled: Boolean = true, decided: Boolean = true, running: Boolean = true, reachable: Int = 2, pending: Int = 0) =
        PulseModel.Status(enabled, decided, running, reachable, pending)

    @Test fun statesAreHonestAndNeverNamePeople() {
        assertEquals(PulseModel.Tile.ACTIVE, PulseModel.view(status()).tile)
        assertEquals("2 contactos · Nada por enviar", PulseModel.view(status()).detail)
        assertEquals("1 contacto · 1 mensaje por enviar", PulseModel.view(status(reachable = 1, pending = 1)).detail)
        assertEquals("Siempre conectado en pausa", PulseModel.view(status(enabled = false, pending = 3)).title)
        assertEquals("3 mensajes por enviar", PulseModel.view(status(enabled = false, pending = 3)).detail)
        assertEquals(PulseModel.Tile.INACTIVE, PulseModel.view(status(running = false)).tile)
        assertEquals("Sin contactos", PulseModel.view(status(reachable = 0)).tileSubtitle)
        assertEquals("Sin configurar", PulseModel.view(status(decided = false, enabled = false)).tileSubtitle)
        // Running only counts when the service really runs: consent alone is not "connected".
        assertFalse(PulseModel.view(status(running = false)).title == "Siempre conectado")
    }

    @Test fun theTileNeverTurnsAlwaysOnOnWithoutTheFirstChoice() {
        assertEquals(PulseModel.Tap.OPEN_APP, PulseModel.tap(status(decided = false, enabled = false)))
        assertEquals(PulseModel.Tap.PAUSE, PulseModel.tap(status()))
        assertEquals(PulseModel.Tap.RESUME, PulseModel.tap(status(enabled = false)))
    }
}
