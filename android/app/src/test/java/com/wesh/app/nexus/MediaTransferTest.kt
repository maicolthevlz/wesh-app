package com.wesh.app.nexus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class MediaTransferTest {
    private fun descriptor(size: Long) = MediaDescriptor("m1", "image/jpeg", "foto.jpg", size, ByteArray(32))

    @Test fun splitsIntoChunksWithShortLastChunk() {
        val file = descriptor(MediaLimits.CHUNK * 2L + 5)
        assertEquals(3, file.chunks)
        assertEquals(MediaLimits.CHUNK, file.length(0))
        assertEquals(5, file.length(2))
        assertEquals(1, descriptor(1).chunks)
        assertEquals(1, descriptor(MediaLimits.CHUNK.toLong()).chunks)
    }

    @Test fun rejectsBadDescriptors() {
        listOf(
            { MediaDescriptor("m", "image/jpeg", "a.jpg", 0, ByteArray(32)) },
            { MediaDescriptor("m", "image/jpeg", "a.jpg", MediaLimits.MAX_SIZE + 1, ByteArray(32)) },
            { MediaDescriptor("m", "Image/JPEG", "a.jpg", 10, ByteArray(32)) },
            { MediaDescriptor("m", "image/jpeg", "../a.jpg", 10, ByteArray(32)) },
            { MediaDescriptor("m", "image/jpeg", "a\u0000.jpg", 10, ByteArray(32)) },
            { MediaDescriptor("m", "image/jpeg", "a".repeat(121), 10, ByteArray(32)) },
            { MediaDescriptor("m", "image/jpeg", "a.jpg", 10, ByteArray(31)) }
        ).forEach { make -> assertTrue(runCatching { make() }.isFailure) }
    }

    @Test fun pullsWithinWindowAndCompletes() {
        val inbox = MediaInbox(descriptor(MediaLimits.CHUNK * 20L))
        val first = inbox.next()
        assertEquals((0 until 8).toList(), first)
        assertEquals(emptyList<Int>(), inbox.next())
        first.forEach { assertTrue(inbox.accept(it, MediaLimits.CHUNK)) }
        assertEquals((8 until 16).toList(), inbox.next())
        assertFalse(inbox.complete)
    }

    @Test fun refusesUnaskedDuplicateOrWrongLengthChunks() {
        val inbox = MediaInbox(descriptor(MediaLimits.CHUNK * 3L + 1))
        assertFalse(inbox.accept(0, MediaLimits.CHUNK))
        inbox.next()
        assertFalse(inbox.accept(0, 10))
        assertTrue(inbox.accept(0, MediaLimits.CHUNK))
        assertFalse(inbox.accept(0, MediaLimits.CHUNK))
        assertFalse(inbox.accept(3, MediaLimits.CHUNK))
        assertTrue(inbox.accept(3, 1))
        assertFalse(inbox.accept(9, 1))
    }

    @Test fun resumesFromBitmapAfterInterruption() {
        val file = descriptor(MediaLimits.CHUNK * 10L)
        val before = MediaInbox(file)
        before.next().take(5).forEach { before.accept(it, MediaLimits.CHUNK) }
        val after = MediaInbox(file, before.bitmap())
        assertEquals(5, after.received)
        assertEquals(listOf(5, 6, 7, 8, 9), after.next())
        listOf(5, 6, 7, 8, 9).forEach { after.accept(it, MediaLimits.CHUNK) }
        assertTrue(after.complete)
        assertEquals(file.size, after.receivedBytes)
    }

    @Test fun resetReasksLostChunksAndDiscardStartsOver() {
        val inbox = MediaInbox(descriptor(MediaLimits.CHUNK * 4L))
        assertEquals(listOf(0, 1, 2, 3), inbox.next())
        inbox.accept(1, MediaLimits.CHUNK)
        inbox.reset()
        assertEquals(listOf(0, 2, 3), inbox.next())
        inbox.discard()
        assertEquals(0, inbox.received)
        assertEquals(listOf(0, 1, 2, 3), inbox.next())
    }

    @Test fun simulatedTransferWithLossAndReconnectMatchesHash() {
        val data = ByteArray(MediaLimits.CHUNK * 7 + 333) { (it * 31).toByte() }
        val hash = MessageDigest.getInstance("SHA-256").digest(data)
        val file = MediaDescriptor("m2", "application/pdf", "doc.pdf", data.size.toLong(), hash)
        val store = arrayOfNulls<ByteArray>(file.chunks)
        var inbox = MediaInbox(file)
        var round = 0
        while (!inbox.complete) {
            val asked = inbox.next()
            if (asked.isEmpty()) { inbox = MediaInbox(file, inbox.bitmap()); continue }
            asked.forEachIndexed { i, index ->
                if ((round + i) % 3 == 0) return@forEachIndexed // lost on the air
                val start = index * MediaLimits.CHUNK
                val chunk = data.copyOfRange(start, minOf(data.size, start + MediaLimits.CHUNK))
                if (inbox.accept(index, chunk.size)) store[index] = chunk
            }
            round++
            if (round % 2 == 0) inbox = MediaInbox(file, inbox.bitmap()) // session dropped
            assertTrue(round < 100)
        }
        val assembled = store.fold(ByteArray(0)) { acc, part -> acc + part!! }
        assertTrue(MessageDigest.getInstance("SHA-256").digest(assembled).contentEquals(hash))
    }

    @Test fun outboxValidatesRequests() {
        val file = descriptor(MediaLimits.CHUNK * 10L)
        assertTrue(MediaOutbox.valid(file, listOf(0, 9)))
        assertFalse(MediaOutbox.valid(file, emptyList()))
        assertFalse(MediaOutbox.valid(file, listOf(1, 1)))
        assertFalse(MediaOutbox.valid(file, listOf(10)))
        assertFalse(MediaOutbox.valid(file, (0 until 9).toList()))
    }

    @Test fun onceOnlyNotesUseATypeEveryVersionAccepts() {
        // The flag rides in the MIME type, so the offer frame stays the same for older WESH builds.
        assertTrue(MediaLimits.MIME.matches(MediaLimits.ONCE_MIME))
        assertTrue(MediaLimits.ONCE_MIME.startsWith("audio/"))
    }

    @Test fun onceOnlyPhotosAreAJpegTypeTooAndBothKindsAreRecognised() {
        assertTrue(MediaLimits.MIME.matches(MediaLimits.ONCE_IMAGE_MIME))
        assertTrue(MediaLimits.once(MediaLimits.ONCE_IMAGE_MIME))
        assertTrue(MediaLimits.once(MediaLimits.ONCE_MIME))
        assertFalse(MediaLimits.once("image/jpeg"))
    }

    @Test fun senderProgressCountsWhatTheReceiverAlreadyHas() {
        var clock = 0L
        val progress = MediaSendProgress { clock }
        val size = MediaLimits.CHUNK * 20L
        assertEquals(0L, progress.bytes("a", size))
        assertTrue(progress.served("a", (0 until 8).toList()))
        assertEquals(MediaLimits.CHUNK * 8L, progress.bytes("a", size))
        // Within half a second the screen is not refreshed again, but the count still grows.
        assertFalse(progress.served("a", listOf(8, 9)))
        assertEquals(MediaLimits.CHUNK * 10L, progress.bytes("a", size))
        // After a restart the receiver asks from chunk 15: everything below it is already there.
        clock = 1000
        val resumed = MediaSendProgress { clock }
        assertTrue(resumed.served("a", listOf(15, 16)))
        assertEquals(MediaLimits.CHUNK * 15L, resumed.bytes("a", size))
        resumed.served("a", (17 until 20).toList() + (15 until 17).toList())
        assertEquals(MediaLimits.CHUNK * 15L, resumed.bytes("a", size))
        progress.forget("a")
        assertEquals(0L, progress.bytes("a", size))
        assertFalse(progress.served("b", emptyList()))
    }
}
