package com.wesh.app.nexus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class LiveShareTest {
    private val bogota = TimeZone.getTimeZone("America/Bogota")

    @Test fun startsANewMessageBeforeTheEditWindowCloses() {
        assertEquals(LiveShare.Step.NEW, LiveShare.step(null, 1_000))
        assertEquals(LiveShare.Step.EDIT, LiveShare.step(0, LiveShare.ROLLOVER_MS - 1))
        assertEquals(LiveShare.Step.NEW, LiveShare.step(0, LiveShare.ROLLOVER_MS))
        assertEquals(LiveShare.Step.NEW, LiveShare.step(10_000, 5_000))
        assertTrue(LiveShare.ROLLOVER_MS < ContentRules.EDIT_WINDOW_MS)
    }

    @Test fun sendsAboutOneReadingAMinute() {
        assertTrue(LiveShare.due(null, 0))
        assertFalse(LiveShare.due(0, 30_000))
        assertTrue(LiveShare.due(0, 58_000))
        assertTrue(LiveShare.durationOk(30) && !LiveShare.durationOk(240))
    }

    @Test fun messagesSayUntilWhenAndWhenItEnded() {
        val place = SafeLocation(6.24420, -75.58120, 12, null)
        val until = 1_797_960_600_000L
        val live = LiveShare.message(place, until, until - 20 * 60_000, false, bogota)
        val parsed = SafeModel.parse(live)!!
        assertEquals(SafeKind.LIVE, parsed.kind)
        assertEquals(6.2442, parsed.location!!.latitude, 1e-9)
        assertEquals("Comparto dónde estoy hasta las ${LiveShare.clock(until, bogota)}. Última lectura: ${LiveShare.clock(until - 20 * 60_000, bogota)}.", parsed.note)
        val ended = SafeModel.parse(LiveShare.message(place, until, until, true, bogota))!!
        assertTrue(ended.note.startsWith("Dejé de compartir mi ubicación."))
        assertTrue(ContentRules.validText(live))
    }
}
