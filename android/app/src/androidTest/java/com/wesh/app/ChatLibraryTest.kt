package com.wesh.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Chats 2.0 local organisation: pins, stars, archive, mute and search (WESH NEXT Block C). */
@RunWith(AndroidJUnit4::class)
class ChatLibraryTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val selfKey = byteArrayOf(6)
    private val peerKey = byteArrayOf(5)
    private val peer = testFingerprint(peerKey)

    private fun library(): Pair<ChatStore, ChatLibrary> {
        val store = ChatStore(context, "library-${UUID.randomUUID()}.db").apply { seedIdentity(selfKey, "Yo"); trust(peer, peerKey, "Ana") }
        return store to ChatLibrary(store)
    }

    @Test fun searchFindsTextAndSkipsDeleted() {
        val (store, library) = library()
        val a = store.queue(peer, "Nos vemos en la Plaza")
        store.queue(peer, "otra cosa")
        assertEquals(listOf(a.id), library.search("plaza", null).map { it.id })
        ChatContent(store, ChatMedia(context, store, "library-media")).hide(peer, a.id)
        assertTrue(library.search("plaza", null).isEmpty())
    }

    @Test fun pinsAreLimitedAndStarsAreListed() {
        val (store, library) = library()
        val ids = List(4) { store.queue(peer, "mensaje $it").id }
        ids.take(3).forEach { library.setFlag(peer, it, "pinned", true) }
        assertTrue(runCatching { library.setFlag(peer, ids[3], "pinned", true) }.isFailure)
        library.setFlag(peer, ids[1], "starred", true)
        assertEquals(listOf(ids[1]), library.search("", null, "starred").map { it.id })
        assertEquals(3, library.search("", peer, "pinned").size)
    }

    @Test fun archiveAndMuteStayOnThisPhone() {
        val (_, library) = library()
        assertFalse(library.muted(peer))
        library.setMuted(peer, 0L)
        assertTrue(library.muted(peer))
        library.setMuted(peer, System.currentTimeMillis() + 60_000)
        assertTrue(library.muted(peer))
        assertFalse(library.muted(peer, System.currentTimeMillis() + 120_000))
        library.setArchived(peer, true)
        assertTrue(library.preferences()[peer]?.archived == true)
        library.setMuted(peer, null)
        assertFalse(library.muted(peer))
    }

    @Test fun draftsAreKeptSealedAndClearedWhenBlank() {
        val (store, library) = library()
        library.setDraft(peer, "Mañana te llevo")
        assertEquals("Mañana te llevo", library.drafts()[peer])
        val raw = store.storage.readableDatabase.rawQuery("SELECT draft FROM chat_preferences WHERE conversation_id = ?", arrayOf(peer))
            .use { it.moveToFirst(); it.getBlob(0) }
        assertFalse(raw.decodeToString().contains("Mañana"))
        library.setDraft(peer, "   ")
        assertEquals(null, library.drafts()[peer])
    }
}
