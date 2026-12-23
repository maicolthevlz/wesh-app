package com.wesh.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** WESH Groups 1 between three local stores (WESH NEXT Block C). Carol is not Bob's contact. */
@RunWith(AndroidJUnit4::class)
class ChatGroupsTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val keys = listOf(byteArrayOf(11), byteArrayOf(12), byteArrayOf(13))
    private val alice = testFingerprint(keys[0])
    private val bob = testFingerprint(keys[1])
    private val carol = testFingerprint(keys[2])

    private fun phone(index: Int, name: String, contacts: List<Pair<Int, String>>): ChatGroups {
        val store = ChatStore(context, "groups-$name-${UUID.randomUUID()}.db")
        store.seedIdentity(keys[index], name)
        contacts.forEach { (other, alias) -> store.trust(testFingerprint(keys[other]), keys[other], alias) }
        return ChatGroups(store)
    }

    @Test fun membershipAndMessagesFollowTrust() {
        val a = phone(0, "Alice", listOf(1 to "Bob", 2 to "Carol"))
        val b = phone(1, "Bob", listOf(0 to "Alice"))
        val c = phone(2, "Carol", listOf(0 to "Alice"))

        val group = a.create("Familia", setOf(bob, carol))
        listOf(b to bob, c to carol).forEach { (phone, pin) ->
            val update = a.pendingUpdates(pin).single()
            assertEquals(1L, phone.applyUpdate(alice, update))
            a.updateAcknowledged(pin, group.id, 1)
            assertTrue(a.pendingUpdates(pin).isEmpty())
        }

        // Bob only has Alice as a contact, so Carol is listed as unreachable for him.
        val sent = b.send(group.id, "hola")
        assertEquals(listOf(carol), sent.unreachable)
        val packet = b.pendingMessages(alice).single() as WeshPacket.GroupMessage
        assertTrue(a.receive(bob, packet))
        assertTrue(a.receive(bob, packet))
        assertTrue(b.acknowledge(alice, group.id, packet.id))
        assertEquals(1, b.messages(group.id).single().delivered)
        assertTrue(b.pendingMessages(alice).isEmpty())

        // Only the admin can change the group.
        val forged = WeshPacket.GroupUpdate(group.id, 9, "Mío", bob, listOf(bob, carol))
        assertNull(a.applyUpdate(bob, forged))
        assertNull(c.applyUpdate(bob, forged.copy(admin = alice, members = listOf(alice, bob, carol))))
    }

    @Test fun removedMemberIsToldAndStops() {
        val a = phone(0, "Alice", listOf(1 to "Bob", 2 to "Carol"))
        val b = phone(1, "Bob", listOf(0 to "Alice", 2 to "Carol"))
        val c = phone(2, "Carol", listOf(0 to "Alice", 1 to "Bob"))
        val group = a.create("Familia", setOf(bob, carol))
        listOf(b to bob, c to carol).forEach { (phone, pin) -> phone.applyUpdate(alice, a.pendingUpdates(pin).single()) }

        a.change(group.id, members = setOf(bob))
        assertEquals(2L, c.applyUpdate(alice, a.pendingUpdates(carol).single()))
        assertEquals(2L, b.applyUpdate(alice, a.pendingUpdates(bob).single()))
        a.updateAcknowledged(carol, group.id, 2)
        assertTrue(a.pendingUpdates(carol).isEmpty())

        assertFalse(c.groups().single().active)
        assertTrue(runCatching { c.send(group.id, "sigo aquí") }.isFailure)
        val late = WeshPacket.GroupMessage(group.id, UUID.randomUUID().toString(), "tarde")
        assertFalse(b.receive(carol, late))
        assertEquals(setOf(alice, bob), b.state(group.id)!!.members)
    }

    @Test fun channelSubscribersOnlyReadAndDoNotSeeEachOther() {
        val a = phone(0, "Alice", listOf(1 to "Bob", 2 to "Carol"))
        val b = phone(1, "Bob", listOf(0 to "Alice"))
        val channel = a.create("Noticias", setOf(bob, carol), channel = true)
        val update = a.pendingUpdates(bob).single()
        assertTrue(update.channel)
        assertEquals(setOf(alice, bob), update.members.toSet())
        b.applyUpdate(alice, update)
        assertTrue(runCatching { b.send(channel.id, "hola") }.isFailure)
        a.send(channel.id, "primera publicación")
        assertTrue(b.receive(alice, a.pendingMessages(bob).single() as WeshPacket.GroupMessage))
        val fake = WeshPacket.GroupMessage(channel.id, UUID.randomUUID().toString(), "no")
        assertFalse(b.receive(carol, fake))
    }
}
