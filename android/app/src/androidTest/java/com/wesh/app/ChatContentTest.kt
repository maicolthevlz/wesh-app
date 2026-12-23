package com.wesh.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** WESH Content 1 between two local stores: replies, reactions, edits and deletions (WESH NEXT Block C). */
@RunWith(AndroidJUnit4::class)
class ChatContentTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val aliceKey = byteArrayOf(4)
    private val bobKey = byteArrayOf(3)
    private val alice = testFingerprint(aliceKey)
    private val bob = testFingerprint(bobKey)

    private class Phone(val store: ChatStore, val content: ChatContent)

    private fun pair(): Pair<Phone, Phone> {
        val tag = UUID.randomUUID().toString()
        val a = ChatStore(context, "content-a-$tag.db").apply { seedIdentity(aliceKey, "Alice"); trust(bob, bobKey, "Bob") }
        val b = ChatStore(context, "content-b-$tag.db").apply { seedIdentity(bobKey, "Bob"); trust(alice, aliceKey, "Alice") }
        return Phone(a, ChatContent(a, ChatMedia(context, a, "content-a-$tag"))) to
            Phone(b, ChatContent(b, ChatMedia(context, b, "content-b-$tag")))
    }

    /** Delivers everything [from] has pending for [to] and returns the answers to [from]. */
    private fun deliver(from: Phone, to: Phone, fromId: String, toId: String) {
        from.content.pending(toId).forEach { action ->
            from.content.acknowledge(toId, action.id, to.content.apply(fromId, action))
        }
    }

    @Test fun replyEditReactAndDeleteTravel() {
        val (alicePhone, bobPhone) = pair()
        val first = alicePhone.store.queue(bob, "¿A las 5?")
        assertTrue(bobPhone.store.receive(alice, first.id, first.body))
        val reply = bobPhone.store.queue(alice, "Sí", first.id)
        assertTrue(alicePhone.store.receive(bob, reply.id, reply.body, first.id))
        assertEquals(first.id, alicePhone.store.messages(bob).last().replyTo)

        alicePhone.content.edit(bob, first.id, "¿A las 6?")
        bobPhone.content.react(alice, first.id, "👍")
        deliver(alicePhone, bobPhone, alice, bob)
        deliver(bobPhone, alicePhone, bob, alice)
        val seenByBob = bobPhone.store.messages(alice).first { it.id == first.id }
        assertEquals("¿A las 6?", seenByBob.body)
        assertTrue(seenByBob.edited)
        assertEquals("👍", alicePhone.content.reactions(bob)[first.id]?.get("peer"))

        // A late copy of the original does not undo the edit.
        assertTrue(bobPhone.store.receive(alice, first.id, "¿A las 5?"))
        assertEquals("¿A las 6?", bobPhone.store.messages(alice).first { it.id == first.id }.body)

        alicePhone.content.requestDelete(bob, first.id)
        assertEquals(ChatContent.DeleteState.PENDING, alicePhone.content.deleteStates(bob)[first.id])
        deliver(alicePhone, bobPhone, alice, bob)
        assertEquals(ChatContent.DeleteState.APPLIED, alicePhone.content.deleteStates(bob)[first.id])
        val gone = bobPhone.store.messages(alice).first { it.id == first.id }
        assertTrue(gone.deleted)
        assertEquals("", gone.body)
        assertTrue(bobPhone.content.reactions(alice)[first.id] == null)
    }

    @Test fun onlyTheAuthorCanEditOrDelete() {
        val (alicePhone, bobPhone) = pair()
        val first = alicePhone.store.queue(bob, "hola")
        assertTrue(bobPhone.store.receive(alice, first.id, first.body))
        // Bob pretends to edit Alice's message: Alice's phone refuses it.
        val forged = WeshPacket.ContentAction(UUID.randomUUID().toString(), 1, 2, first.id, "otra cosa")
        assertFalse(alicePhone.content.apply(bob, forged))
        assertEquals("hola", alicePhone.store.messages(bob).first().body)
        assertTrue(runCatching { bobPhone.content.edit(alice, first.id, "x") }.isFailure)
        assertTrue(runCatching { bobPhone.content.requestDelete(alice, first.id) }.isFailure)
    }

    @Test fun localDeleteStaysDeleted() {
        val (alicePhone, bobPhone) = pair()
        val first = alicePhone.store.queue(bob, "secreto")
        assertTrue(bobPhone.store.receive(alice, first.id, first.body))
        bobPhone.content.hide(alice, first.id)
        assertTrue(bobPhone.store.messages(alice).none { it.id == first.id })
        // The sender retries because the receipt was lost: the message does not come back.
        assertTrue(bobPhone.store.receive(alice, first.id, first.body))
        assertTrue(bobPhone.store.messages(alice).none { it.id == first.id })
    }

    @Test fun timerTravelsAndExpiredMessagesLeaveBothPhones() {
        val (alicePhone, bobPhone) = pair()
        alicePhone.content.setTimer(bob, 86_400)
        deliver(alicePhone, bobPhone, alice, bob)
        assertEquals(86_400L, bobPhone.content.timer(alice))
        val sent = alicePhone.store.queue(bob, "Se borra mañana")
        assertTrue(bobPhone.store.receive(alice, sent.id, sent.body))
        val later = System.currentTimeMillis() + 86_400_000L + 1_000L
        assertTrue(alicePhone.content.expire(later).isNotEmpty())
        assertTrue(bobPhone.content.expire(later).isNotEmpty())
        assertTrue(alicePhone.store.messages(bob).none { it.id == sent.id })
        assertTrue(bobPhone.store.messages(alice).none { it.id == sent.id })
        // A late copy does not bring it back.
        assertTrue(bobPhone.store.receive(alice, sent.id, sent.body))
        assertTrue(bobPhone.store.messages(alice).none { it.id == sent.id })

        bobPhone.content.setTimer(alice, 0)
        deliver(bobPhone, alicePhone, bob, alice)
        assertEquals(0L, alicePhone.content.timer(bob))
        val kept = alicePhone.store.queue(bob, "Este se queda")
        assertTrue(alicePhone.content.expire(later).isEmpty())
        assertTrue(alicePhone.store.messages(bob).any { it.id == kept.id })
    }
}
