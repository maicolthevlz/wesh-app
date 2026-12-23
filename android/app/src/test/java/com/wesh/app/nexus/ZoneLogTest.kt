package com.wesh.app.nexus

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ZoneLogTest {
    private val zone = "00000000-0000-4000-8000-0000000000aa"
    private val other = "00000000-0000-4000-8000-0000000000bb"
    private fun uuid(n: Int) = "00000000-0000-4000-8000-%012x".format(n)

    private class Person(val keys: KeyPair) {
        val spki: ByteArray = keys.public.encoded
        val fp: String = MessageDigest.getInstance("SHA-256").digest(spki).joinToString("") { "%02x".format(it) }
        var seq = 0L
    }

    private fun person() = Person(KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair())
    private val admin = person()
    private val bob = person()
    private val carol = person()
    private var clock = 0L

    private fun op(p: Person, action: ZoneAction, lamport: Long = ++clock, time: Long = 1_000 + lamport) =
        ZoneCodec.sign(zone, ++p.seq, lamport, time, action, p.spki, p.keys.private)

    private fun members() = setOf(admin.fp, bob.fp, carol.fp)

    @Test fun signedOperationsRoundTripAndRejectTampering() {
        val note = op(bob, ZoneAction.NoteSet(uuid(1), "Plan", "Llevar agua\nY linternas", ""))
        val read = ZoneCodec.decode(note.bytes, zone)
        assertEquals(bob.fp, read.author)
        assertEquals(note.action, read.action)
        assertEquals("${bob.fp}:1", read.id)
        assertTrue(runCatching { ZoneCodec.decode(note.bytes, other) }.isFailure)
        for (i in listOf(20, 60, note.bytes.size - 3)) {
            val tampered = note.bytes.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() }
            assertTrue("byte $i", runCatching { ZoneCodec.decode(tampered, zone) }.isFailure)
        }
        assertTrue(runCatching { ZoneCodec.decode(note.bytes + 0, zone) }.isFailure)
        assertTrue(runCatching { op(bob, ZoneAction.NoteSet(uuid(2), "", "x", "")) }.isFailure)
        assertTrue(runCatching { op(bob, ZoneAction.PollCreate(uuid(3), "¿Qué?", listOf("Sí"), false)) }.isFailure)
        assertTrue(runCatching { op(bob, ZoneAction.PollCreate(uuid(3), "¿Qué?", listOf("Sí", "sí"), false)) }.isFailure)
        assertTrue(runCatching { op(bob, ZoneAction.NoteSet(uuid(2), "x", "y".repeat(ZoneLimits.MAX_NOTE + 1), "")) }.isFailure)
        val every = listOf(
            ZoneAction.NoteRemove(uuid(1)), ZoneAction.ListCreate(uuid(4), "Compras"), ZoneAction.ListRemove(uuid(4)),
            ZoneAction.ItemAdd(uuid(4), uuid(5), "Pan"), ZoneAction.ItemSet(uuid(5), "Pan", true), ZoneAction.ItemRemove(uuid(5)),
            ZoneAction.PollCreate(uuid(6), "¿Cuándo?", listOf("Lunes", "Martes"), true), ZoneAction.Vote(uuid(6), setOf(0, 1)),
            ZoneAction.PollClose(uuid(6)), ZoneAction.EventSet(uuid(7), "Reunión", 10_000, 20_000, "Parque"),
            ZoneAction.EventRemove(uuid(7)), ZoneAction.Rsvp(uuid(7), 2), ZoneAction.Announce(uuid(8), "Hola"),
            ZoneAction.Role(bob.fp, true), ZoneAction.Hide(uuid(1), true), ZoneAction.Meta("Barrio", 0))
        every.forEach { assertEquals(it, ZoneCodec.decode(op(admin, it).bytes, zone).action) }
    }

    @Test fun replayConvergesWhateverTheArrivalOrder() {
        val ops = listOf(
            op(admin, ZoneAction.ListCreate(uuid(1), "Compras")),
            op(bob, ZoneAction.ItemAdd(uuid(1), uuid(2), "Pan")),
            op(carol, ZoneAction.ItemAdd(uuid(1), uuid(3), "Leche")),
            op(bob, ZoneAction.ItemSet(uuid(3), "Leche", true)),
            op(carol, ZoneAction.ItemRemove(uuid(2))),
            op(bob, ZoneAction.ItemSet(uuid(2), "Pan integral", false)),
            op(bob, ZoneAction.PollCreate(uuid(4), "¿Sábado?", listOf("Sí", "No"), false)),
            op(carol, ZoneAction.Vote(uuid(4), setOf(0))),
            op(admin, ZoneAction.Vote(uuid(4), setOf(1))),
            op(carol, ZoneAction.Vote(uuid(4), setOf(1))),
            op(bob, ZoneAction.Vote(uuid(4), setOf(0, 1))))
        val first = ZoneReplay.replay(admin.fp, members(), ops)
        repeat(20) { seed -> assertEquals(first, ZoneReplay.replay(admin.fp, members(), ops.shuffled(java.util.Random(seed.toLong())))) }
        assertEquals(listOf("Leche"), first.lists.single().items.map { it.text })
        assertTrue(first.lists.single().items.single().done)
        assertEquals(listOf(0, 2), first.polls.single().tally())
    }

    @Test fun concurrentNoteEditsKeepTheReplacedText() {
        val created = op(admin, ZoneAction.NoteSet(uuid(1), "Turnos", "Lunes: Ana", ""))
        val bobEdit = op(bob, ZoneAction.NoteSet(uuid(1), "Turnos", "Lunes: Ana\nMartes: Bob", created.id), lamport = 10)
        val carolEdit = op(carol, ZoneAction.NoteSet(uuid(1), "Turnos", "Lunes: Ana\nMartes: Carol", created.id), lamport = 10)
        val view = ZoneReplay.replay(admin.fp, members(), listOf(created, carolEdit, bobEdit))
        val note = view.notes.single()
        val (winner, loser) = listOf(bobEdit, carolEdit).sortedWith(ZoneReplay.order).reversed()
        assertEquals((winner.action as ZoneAction.NoteSet).text, note.text)
        assertEquals((loser.action as ZoneAction.NoteSet).text, note.previous?.text)
        val merged = op(admin, ZoneAction.NoteSet(uuid(1), "Turnos", "Lunes: Ana\nMartes: Bob y Carol", note.version), lamport = 11)
        assertNull(ZoneReplay.replay(admin.fp, members(), listOf(created, carolEdit, bobEdit, merged)).notes.single().previous)
    }

    @Test fun permissionsFollowRolesInLogOrder() {
        val early = op(bob, ZoneAction.Announce(uuid(1), "Antes del rol"))
        val promote = op(admin, ZoneAction.Role(bob.fp, true))
        val later = op(bob, ZoneAction.Announce(uuid(2), "Ya modero"))
        val hide = op(bob, ZoneAction.Hide(uuid(3), true))
        val poll = op(carol, ZoneAction.PollCreate(uuid(3), "¿Comida?", listOf("Sí", "No"), false))
        val carolRole = op(carol, ZoneAction.Role(carol.fp, true))
        val view = ZoneReplay.replay(admin.fp, members(), listOf(later, hide, poll, promote, early, carolRole))
        assertEquals(listOf("Ya modero"), view.announcements.map { it.text })
        assertEquals(ZoneRole.MODERATOR, view.role(bob.fp))
        assertEquals(ZoneRole.MEMBER, view.role(carol.fp))
        assertTrue(view.polls.isEmpty())
        val demote = op(admin, ZoneAction.Role(bob.fp, false))
        val afterDemote = op(bob, ZoneAction.Announce(uuid(4), "Ya no"))
        val removeNote = op(carol, ZoneAction.NoteSet(uuid(5), "Mía", "x", ""))
        val bobRemove = op(bob, ZoneAction.NoteRemove(uuid(5)))
        val v2 = ZoneReplay.replay(admin.fp, members(), listOf(early, promote, later, demote, afterDemote, removeNote, bobRemove))
        assertEquals(listOf("Ya modero"), v2.announcements.map { it.text })
        assertEquals(1, v2.notes.size)
    }

    @Test fun removedMembersStopCountingAndTemporaryZonesEnd() {
        val bobNote = op(bob, ZoneAction.NoteSet(uuid(1), "Bob", "x", ""))
        assertTrue(ZoneReplay.replay(admin.fp, setOf(admin.fp, carol.fp), listOf(bobNote)).notes.isEmpty())
        val meta = op(admin, ZoneAction.Meta("Feria", 5_000), time = 1_000)
        val before = op(carol, ZoneAction.Announce(uuid(2), "x"), time = 4_000)
        val after = op(carol, ZoneAction.NoteSet(uuid(3), "Tarde", "y", ""), time = 6_000)
        val view = ZoneReplay.replay(admin.fp, members(), listOf(meta, before, after))
        assertTrue(view.ended(5_000))
        assertFalse(view.ended(4_999))
        assertTrue(view.notes.isEmpty())
        val extended = op(admin, ZoneAction.Meta("Feria", 0), time = 7_000)
        assertFalse(ZoneReplay.replay(admin.fp, members(), listOf(meta, extended)).ended(10_000))
    }

    @Test fun syncSendsOnlyWhatIsMissingAndInOrder() {
        val a = (1..5).map { op(admin, ZoneAction.Announce(uuid(it), "Aviso $it")) }
        val b = (1..3).map { op(bob, ZoneAction.NoteSet(uuid(100 + it), "N$it", "t", "")) }
        val local = a + b
        assertEquals(mapOf(admin.fp to 5L, bob.fp to 3L), ZoneSync.vector(local))
        assertEquals(mapOf(admin.fp to 2L), ZoneSync.vector(a.take(2) + a[3]))
        val missing = ZoneSync.missing(local, mapOf(admin.fp to 3L))
        assertEquals(a.drop(3).map { it.id }.toSet() + b.map { it.id }, missing.map { it.id }.toSet())
        assertTrue(missing.indexOf(b[0]) < missing.indexOf(b[1]))
        assertEquals(1, ZoneSync.missing(local, emptyMap(), budget = local.maxOf { it.bytes.size } + 2).size)
        assertTrue(ZoneSync.behind(mapOf(admin.fp to 3L), mapOf(admin.fp to 5L)))
        assertFalse(ZoneSync.behind(mapOf(admin.fp to 5L, bob.fp to 1L), mapOf(admin.fp to 5L)))
        val ceiling = ZoneSync.ceiling(local)
        assertEquals(ZoneSync.Accept.STORE, ZoneSync.accept(b[1], 1, true, 10, ceiling))
        assertEquals(ZoneSync.Accept.DUPLICATE, ZoneSync.accept(b[0], 1, true, 10, ceiling))
        assertEquals(ZoneSync.Accept.GAP, ZoneSync.accept(b[2], 1, true, 10, ceiling))
        assertEquals(ZoneSync.Accept.REJECT, ZoneSync.accept(b[1], 1, false, 10, ceiling))
        assertEquals(ZoneSync.Accept.REJECT, ZoneSync.accept(b[1], 1, true, ZoneLimits.MAX_OPS, ceiling))
        val far = op(carol, ZoneAction.Announce(uuid(50), "x"), lamport = ceiling + 1)
        assertEquals(ZoneSync.Accept.REJECT, ZoneSync.accept(far, 0, true, 10, ceiling))
    }

    @Test fun threePhonesConvergeThroughAnyMember() {
        // Admin and Carol never meet: Bob carries the log between them.
        val logs = mapOf(admin.fp to mutableListOf<ZoneOp>(), bob.fp to mutableListOf(), carol.fp to mutableListOf())
        fun write(p: Person, action: ZoneAction) { logs.getValue(p.fp) += op(p, action) }
        fun exchange(x: Person, y: Person) {
            repeat(3) {
                for ((from, to) in listOf(x to y, y to x)) {
                    val target = logs.getValue(to.fp)
                    ZoneSync.missing(logs.getValue(from.fp), ZoneSync.vector(target)).forEach { incoming ->
                        val decoded = ZoneCodec.decode(incoming.bytes, zone)
                        val held = ZoneSync.vector(target)[decoded.author] ?: 0
                        if (ZoneSync.accept(decoded, held, decoded.author in members(), target.size, ZoneSync.ceiling(target)) == ZoneSync.Accept.STORE)
                            target += decoded
                    }
                }
            }
        }
        write(admin, ZoneAction.Meta("Barrio norte", 0))
        write(admin, ZoneAction.EventSet(uuid(1), "Limpieza", 50_000, 60_000, "Plaza"))
        exchange(admin, bob)
        write(carol, ZoneAction.Rsvp(uuid(1), 1))
        write(bob, ZoneAction.Rsvp(uuid(1), 2))
        exchange(bob, carol)
        exchange(bob, admin)
        val views = logs.mapValues { (_, ops) -> ZoneReplay.replay(admin.fp, members(), ops) }
        assertEquals(1, views.values.toSet().size)
        val event = views.getValue(admin.fp).events.single()
        assertEquals(mapOf(carol.fp to 1, bob.fp to 2), event.answers)
        assertNotNull(views.getValue(carol.fp).description)
        assertEquals("Barrio norte", views.getValue(carol.fp).description)
    }
}
