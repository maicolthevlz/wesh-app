package com.wesh.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wesh.app.nexus.SwarmLimits
import com.wesh.app.nexus.SwarmPlanner
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * WESH Swarm 1, Air 1 and Network Memory between three local stores (WESH NEXT Block D).
 * Alice posts a file in a group; Bob downloads half from Alice, Alice leaves, and Bob finishes the
 * file from Carol's copy. No radios: chunks are handed over the way the engine would.
 */
@RunWith(AndroidJUnit4::class)
class ChatSwarmTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val keys = listOf(byteArrayOf(21), byteArrayOf(22), byteArrayOf(23), byteArrayOf(24))
    private val alice = testFingerprint(keys[0])
    private val bob = testFingerprint(keys[1])
    private val carol = testFingerprint(keys[2])
    private val dave = testFingerprint(keys[3])

    private class Phone(val groups: ChatGroups, val swarm: ChatSwarm)

    private fun phone(index: Int, name: String, contacts: List<Int>): Phone {
        val tag = "$name-${UUID.randomUUID()}"
        val store = ChatStore(context, "swarm-$tag.db")
        store.seedIdentity(keys[index], name)
        contacts.forEach { other -> store.trust(testFingerprint(keys[other]), keys[other], "P$other") }
        val groups = ChatGroups(store)
        return Phone(groups, ChatSwarm(context, store, groups, "swarm-$tag"))
    }

    /** Moves every chunk [from] holds that [to] still needs, as the engine would after SwarmHave. */
    private fun pull(to: Phone, from: Phone, fromPin: String, root: ByteArray, limit: Int = Int.MAX_VALUE): Int {
        val planner = to.swarm.planner(root) ?: return 0
        val manifest = to.swarm.manifest(root)!!
        planner.announce(fromPin, java.util.BitSet.valueOf(from.swarm.bitmap(root)))
        var moved = 0
        while (moved < limit) {
            val wanted = planner.next(fromPin).ifEmpty { break }
            for (index in wanted) {
                if (moved == limit) break
                val (data, proof) = from.swarm.chunk(root, index)!!
                val valid = manifest.check(index, data, proof)
                assertEquals(SwarmPlanner.Outcome.STORED, planner.received(fromPin, index, valid))
                to.swarm.store(root, index, data, proof, planner.bitmap(), planner.complete)
                moved++
            }
        }
        planner.forget(fromPin)
        return moved
    }

    @Test fun aFileSurvivesTheDepartureOfWhoPostedIt() {
        val a = phone(0, "Alice", listOf(1, 2))
        val b = phone(1, "Bob", listOf(0, 2))
        val c = phone(2, "Carol", listOf(0, 1))
        val group = a.groups.create("Familia", setOf(bob, carol))
        listOf(b to bob, c to carol).forEach { (phone, pin) -> phone.groups.applyUpdate(alice, a.groups.pendingUpdates(pin).single()) }

        val bytes = ByteArray(SwarmLimits.CHUNK * 5 + 123) { (it * 13).toByte() }
        val sent = a.swarm.share(group.id, "application/pdf", "plan.pdf", bytes.inputStream())
        val offer = a.groups.pendingMessages(bob).single() as WeshPacket.GroupFile
        assertEquals("plan.pdf", offer.name)
        listOf(b, c).forEach { phone ->
            assertTrue(phone.groups.receiveFile(alice, offer, {}) { db -> phone.swarm.accept(db, offer) })
        }
        // Carol gets everything from Alice. Bob only gets three chunks before Alice leaves.
        assertEquals(6, pull(c, a, alice, offer.root))
        assertEquals("complete", c.groups.messages(group.id).single().file!!.state)
        assertEquals(3, pull(b, a, alice, offer.root, limit = 3))
        assertEquals("receiving", b.groups.messages(group.id).single().file!!.state)
        // Network Memory: Carol shares copies in this group, so she may serve Bob.
        assertTrue(c.swarm.serves(bob, offer.root))
        pull(b, c, carol, offer.root)
        assertEquals("complete", b.groups.messages(group.id).single().file!!.state)
        val out = File(context.cacheDir, "swarm-${UUID.randomUUID()}")
        assertNotNull(b.swarm.export(group.id, offer.id, out))
        assertArrayEquals(bytes, out.readBytes())
        out.delete()
        assertEquals(sent.message.id, offer.id)
    }

    @Test fun onlyMembersWhoShareCopiesServeAndForgedChunksAreRefused() {
        val a = phone(0, "Alice", listOf(1, 2, 3))
        val b = phone(1, "Bob", listOf(0, 2, 3))
        val c = phone(2, "Carol", listOf(0, 1))
        val group = a.groups.create("Trabajo", setOf(bob, carol))
        listOf(b to bob, c to carol).forEach { (phone, pin) -> phone.groups.applyUpdate(alice, a.groups.pendingUpdates(pin).single()) }
        a.swarm.share(group.id, "text/plain", "nota.txt", ByteArray(40) { 1 }.inputStream())
        val offer = a.groups.pendingMessages(bob).single() as WeshPacket.GroupFile
        assertTrue(b.groups.receiveFile(alice, offer, {}) { db -> b.swarm.accept(db, offer) })
        // Dave is a contact of Bob and Alice but not in the group.
        assertFalse(a.swarm.serves(dave, offer.root))
        assertFalse(a.swarm.shared(dave, offer.root))
        assertTrue(a.swarm.serves(bob, offer.root))
        // Bob turned copies off: he still downloads, but does not pass the file on.
        b.groups.setServeCopies(group.id, false)
        pull(b, a, alice, offer.root)
        assertFalse(b.swarm.serves(carol, offer.root))
        // A different file under an already known root is refused and nothing is stored.
        val clash = offer.copy(id = UUID.randomUUID().toString(), size = offer.size + 1)
        assertFalse(b.groups.receiveFile(alice, clash, {}) { db -> b.swarm.accept(db, clash) })
        assertEquals(1, b.groups.messages(group.id).size)
        // A forged chunk does not pass the proof.
        val manifest = b.swarm.manifest(offer.root)!!
        val (data, proof) = a.swarm.chunk(offer.root, 0)!!
        assertFalse(manifest.check(0, data.copyOf().also { it[0] = 9 }, proof))
        // Freeing the space keeps the message and allows downloading again.
        assertTrue(b.swarm.release(ChatSwarm.hex(offer.root)))
        assertEquals(0, b.groups.messages(group.id).single().file!!.received)
        assertNull(b.swarm.chunk(offer.root, 0))
        assertTrue(b.swarm.pause(ChatSwarm.hex(offer.root), false))
        pull(b, a, alice, offer.root)
        assertEquals("complete", b.groups.messages(group.id).single().file!!.state)
        // Forgetting the group removes the files nobody refers to.
        b.groups.forget(group.id)
        assertEquals(1, b.swarm.sweep())
    }
}
