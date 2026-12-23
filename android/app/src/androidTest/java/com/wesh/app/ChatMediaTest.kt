package com.wesh.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wesh.app.nexus.MediaLimits
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** WESH Media 1 between two local stores: sealed chunks, resume and hash check (WESH NEXT Block C). */
@RunWith(AndroidJUnit4::class)
class ChatMediaTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val aliceKey = byteArrayOf(2)
    private val bobKey = byteArrayOf(1)
    private val alice = testFingerprint(aliceKey)
    private val bob = testFingerprint(bobKey)

    private fun pair(): Pair<Pair<ChatStore, ChatMedia>, Pair<ChatStore, ChatMedia>> {
        val tag = UUID.randomUUID().toString()
        val senderStore = ChatStore(context, "media-a-$tag.db").apply { seedIdentity(aliceKey, "Alice"); trust(bob, bobKey, "Bob") }
        val receiverStore = ChatStore(context, "media-b-$tag.db").apply { seedIdentity(bobKey, "Bob"); trust(alice, aliceKey, "Alice") }
        return (senderStore to ChatMedia(context, senderStore, "media-a-$tag")) to
            (receiverStore to ChatMedia(context, receiverStore, "media-b-$tag"))
    }

    @Test fun fileArrivesWholeAcrossAnInterruption() {
        val (sender, receiver) = pair()
        val data = ByteArray(MediaLimits.CHUNK * 5 + 77) { (it * 7).toByte() }
        val queued = sender.second.queue(bob, "image/jpeg", "foto.jpg", data.inputStream())
        assertEquals("sending", queued.media?.state)
        val offer = sender.second.offer(bob, queued.id)!!
        assertEquals("foto.jpg", offer.name)

        var inbox = (receiver.second.incoming(alice, offer) as ChatMedia.Incoming.Receiving).inbox
        inbox.next().take(3).forEach { index ->
            val chunk = sender.second.chunk(bob, queued.id, index)!!
            assertTrue(inbox.accept(index, chunk.size))
            receiver.second.store(alice, queued.id, index, chunk, inbox.bitmap())
        }
        // The session drops; a new offer resumes from what is stored.
        inbox = (receiver.second.incoming(alice, offer) as ChatMedia.Incoming.Receiving).inbox
        assertEquals(3, inbox.received)
        while (!inbox.complete) inbox.next().forEach { index ->
            val chunk = sender.second.chunk(bob, queued.id, index)!!
            inbox.accept(index, chunk.size)
            receiver.second.store(alice, queued.id, index, chunk, inbox.bitmap())
        }
        assertEquals(ChatMedia.Finish.DELIVERED, receiver.second.finish(alice, queued.id))
        assertEquals(ChatMedia.Incoming.Complete, receiver.second.incoming(alice, offer))
        val target = File(context.cacheDir, "media-test-${UUID.randomUUID()}")
        assertEquals("image/jpeg" to "foto.jpg", receiver.second.export(alice, queued.id, target))
        assertArrayEquals(data, target.readBytes())
        target.delete()
        assertEquals("complete", receiver.first.messages(alice).single().media?.state)
    }

    @Test fun corruptedFileIsRetriedOnceThenRefused() {
        val (sender, receiver) = pair()
        val data = ByteArray(1000) { it.toByte() }
        val queued = sender.second.queue(bob, "application/pdf", "doc.pdf", data.inputStream())
        val offer = sender.second.offer(bob, queued.id)!!.let { it.copy(sha256 = ByteArray(32)) }
        repeat(2) { attempt ->
            val inbox = (receiver.second.incoming(alice, offer) as ChatMedia.Incoming.Receiving).inbox
            inbox.next().forEach { index ->
                val chunk = sender.second.chunk(bob, queued.id, index)!!
                inbox.accept(index, chunk.size)
                receiver.second.store(alice, queued.id, index, chunk, inbox.bitmap())
            }
            assertEquals(if (attempt == 0) ChatMedia.Finish.RETRY else ChatMedia.Finish.REFUSED,
                receiver.second.finish(alice, queued.id))
        }
        assertEquals(ChatMedia.Incoming.Refused, receiver.second.incoming(alice, offer))
        sender.second.refused(bob, queued.id)
        assertTrue(sender.first.pending(bob).isEmpty())
    }
}
