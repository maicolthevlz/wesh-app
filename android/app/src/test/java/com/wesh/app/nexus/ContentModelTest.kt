package com.wesh.app.nexus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContentModelTest {
    private val theirs = ContentTarget(fromPeer = true, deleted = false, hasFile = false)
    private val mine = ContentTarget(fromPeer = false, deleted = false, hasFile = false)

    @Test
    fun reactionsApplyToAnyMessageStillThere() {
        assertEquals(ContentRules.Decision.APPLY, ContentRules.accept(1, 1, "👍", theirs))
        assertEquals(ContentRules.Decision.APPLY, ContentRules.accept(1, 1, "❤️", mine))
        assertEquals(ContentRules.Decision.APPLY, ContentRules.accept(1, 1, "", mine))
        assertEquals(ContentRules.Decision.IGNORE, ContentRules.accept(1, 1, "a b", mine))
        assertEquals(ContentRules.Decision.IGNORE, ContentRules.accept(1, 1, "x".repeat(17), mine))
        assertEquals(ContentRules.Decision.IGNORE, ContentRules.accept(1, 1, "👍", mine.copy(deleted = true)))
        assertEquals(ContentRules.Decision.IGNORE, ContentRules.accept(1, 1, "👍", null))
    }

    @Test
    fun onlyTheAuthorEditsOrDeletes() {
        assertEquals(ContentRules.Decision.APPLY, ContentRules.accept(1, 2, "corregido", theirs))
        assertEquals(ContentRules.Decision.IGNORE, ContentRules.accept(1, 2, "corregido", mine))
        assertEquals(ContentRules.Decision.IGNORE, ContentRules.accept(1, 2, "  ", theirs))
        assertEquals(ContentRules.Decision.IGNORE, ContentRules.accept(1, 2, "x", theirs.copy(hasFile = true)))
        assertEquals(ContentRules.Decision.APPLY, ContentRules.accept(1, 3, "", theirs))
        assertEquals(ContentRules.Decision.IGNORE, ContentRules.accept(1, 3, "", mine))
        assertEquals(ContentRules.Decision.IGNORE, ContentRules.accept(1, 3, "texto", theirs))
    }

    @Test
    fun unknownVersionsAndKindsChangeNothing() {
        assertEquals(ContentRules.Decision.IGNORE, ContentRules.accept(2, 1, "👍", theirs))
        assertEquals(ContentRules.Decision.IGNORE, ContentRules.accept(1, 9, "👍", theirs))
    }

    @Test
    fun editingIsForOwnTextForFifteenMinutes() {
        val sent = 1_000_000L
        assertTrue(ContentRules.canEdit(true, sent, sent + ContentRules.EDIT_WINDOW_MS, false, false))
        assertFalse(ContentRules.canEdit(true, sent, sent + ContentRules.EDIT_WINDOW_MS + 1, false, false))
        assertFalse(ContentRules.canEdit(false, sent, sent, false, false))
        assertFalse(ContentRules.canEdit(true, sent, sent, true, false))
        assertFalse(ContentRules.canEdit(true, sent, sent, false, true))
        assertFalse(ContentRules.canEdit(true, sent, sent - 1, false, false))
        assertTrue(ContentRules.canRequestDelete(true, false))
        assertFalse(ContentRules.canRequestDelete(false, false))
    }

    @Test
    fun timersAreAFixedSetAboutNoMessage() {
        assertEquals(ContentRules.Decision.APPLY, ContentRules.accept(1, 4, "86400", null))
        assertEquals(ContentRules.Decision.APPLY, ContentRules.accept(1, 4, "0", null))
        assertEquals(ContentRules.Decision.IGNORE, ContentRules.accept(1, 4, "60", null))
        assertEquals(ContentRules.Decision.IGNORE, ContentRules.accept(1, 4, "086400", null))
        assertEquals(ContentRules.Decision.IGNORE, ContentRules.accept(1, 4, "", null))
        assertEquals(ContentRules.Decision.IGNORE, ContentRules.accept(2, 4, "86400", null))
    }

    @Test
    fun playedIsOnlyAcceptedAboutAFileThisPhoneSent() {
        val mine = ContentTarget(fromPeer = false, deleted = false, hasFile = true)
        assertEquals(ContentRules.Decision.APPLY, ContentRules.accept(1, ContentKind.PLAYED.code, "", mine))
        assertEquals(ContentRules.Decision.IGNORE, ContentRules.accept(1, ContentKind.PLAYED.code, "", mine.copy(fromPeer = true)))
        assertEquals(ContentRules.Decision.IGNORE, ContentRules.accept(1, ContentKind.PLAYED.code, "", mine.copy(hasFile = false)))
        assertEquals(ContentRules.Decision.IGNORE, ContentRules.accept(1, ContentKind.PLAYED.code, "x", mine))
        assertEquals(ContentRules.Decision.IGNORE, ContentRules.accept(1, ContentKind.PLAYED.code, "", null))
    }

    @Test fun zoneHistoryTimesRoundTripAndNeverMoveForward() {
        val group = "00000000-0000-4000-8000-00000000000a"
        assertEquals(group to 1_700_000_000_000L, ZoneHistory.decode(ZoneHistory.encode(group, 1_700_000_000_000L)))
        assertEquals(null, ZoneHistory.decode("$group -5"))
        assertEquals(null, ZoneHistory.decode("$group 0012"))
        assertEquals(null, ZoneHistory.decode("not-a-group 12"))
        assertEquals(null, ZoneHistory.decode("$group 12 13"))
        assertEquals(100L, ZoneHistory.placedAt(100, 200))
        assertEquals(null, ZoneHistory.placedAt(300, 200))
        assertEquals(ContentKind.ZONE_TIME, ContentKind.of(6))
    }
}
