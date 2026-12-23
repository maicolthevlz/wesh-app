package com.wesh.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wesh.app.nexus.ZoneAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.UUID

/**
 * WESH Zones 2.0 between three local stores (WESH NEXT Block E). Alice creates a zone and lets Bob
 * and Carol in; while Alice is away, Bob carries the signed log to Carol and back. No radios: the
 * operations are handed over the way the engine would after ZoneHave.
 */
@RunWith(AndroidJUnit4::class)
class ChatZonesTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val keys: List<KeyPair> = List(3) {
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    }
    private val pins = keys.map { testFingerprint(it.public.encoded) }

    private class Phone(val store: ChatStore, val groups: ChatGroups, val zones: ChatZones)

    private fun phone(index: Int, name: String, contacts: List<Int>): Phone {
        val store = ChatStore(context, "zones-$name-${UUID.randomUUID()}.db")
        store.seedIdentity(keys[index].public.encoded, name)
        contacts.forEach { other -> store.trust(pins[other], keys[other].public.encoded, "P$other") }
        val groups = ChatGroups(store)
        return Phone(store, groups, ChatZones(store, groups) { keys[index].public.encoded to keys[index].private })
    }

    /** One full exchange of the zone log between two phones that meet. */
    private fun meet(x: Phone, xPin: String, y: Phone, yPin: String, zone: String) {
        repeat(4) {
            y.zones.receive(zone, xPin, x.zones.missing(zone, y.zones.announcement(zone)).map { it.bytes })
            x.zones.receive(zone, yPin, y.zones.missing(zone, x.zones.announcement(zone)).map { it.bytes })
        }
    }

    @Test fun theLogReachesEveryoneAndStaysWhenTheCreatorIsAway() {
        val a = phone(0, "Alice", listOf(1, 2))
        val b = phone(1, "Bob", listOf(0, 2))
        val c = phone(2, "Carol", listOf(0, 1))
        val zone = a.zones.create("Barrio norte", "Vecinos de la cuadra")
        assertTrue(a.groups.groups().none { it.state.id == zone.id })
        a.groups.change(zone.id, members = setOf(pins[0], pins[1], pins[2]))
        listOf(b to pins[1], c to pins[2]).forEach { (p, pin) -> p.groups.applyUpdate(pins[0], a.groups.pendingUpdates(pin).single()) }
        assertTrue(b.groups.state(zone.id)!!.zone)
        val list = a.zones.act(zone.id, ZoneAction.ListCreate(UUID.randomUUID().toString(), "Limpieza"))
        meet(a, pins[0], b, pins[1], zone.id)
        // Alice leaves for the day: Bob alone carries her list to Carol, and Carol answers through Bob.
        b.zones.act(zone.id, ZoneAction.ItemAdd((list.action as ZoneAction.ListCreate).list, UUID.randomUUID().toString(), "Bolsas"))
        meet(b, pins[1], c, pins[2], zone.id)
        val carolView = c.zones.zone(zone.id)!!.view
        assertEquals("Vecinos de la cuadra", carolView.description)
        assertEquals(listOf("Bolsas"), carolView.lists.single().items.map { it.text })
        c.zones.act(zone.id, ZoneAction.ItemSet(carolView.lists.single().items.single().id, "Bolsas", true))
        meet(c, pins[2], b, pins[1], zone.id)
        meet(b, pins[1], a, pins[0], zone.id)
        val views = listOf(a, b, c).map { it.zones.zone(zone.id)!!.view }
        assertEquals(1, views.toSet().size)
        assertTrue(views[0].lists.single().items.single().done)
    }

    @Test fun joinRequestsRolesAndExpulsion() {
        val a = phone(0, "Alice", listOf(1, 2))
        val b = phone(1, "Bob", listOf(0))
        val zone = a.zones.create("Feria").id
        assertTrue(runCatching { b.zones.requestJoin("WESH:Z1:nada") }.isFailure)
        assertEquals(zone, b.zones.requestJoin(ChatZones.inviteCode(pins[0], zone)))
        assertEquals(listOf(zone), b.zones.joinsFor(pins[0]))
        b.zones.joinSent(zone)
        assertTrue(b.zones.joinsFor(pins[0]).isEmpty())
        assertTrue(a.zones.onJoinRequest(pins[1], zone))
        assertFalse(a.zones.onJoinRequest(pins[1], zone))
        assertFalse(b.zones.onJoinRequest(pins[0], zone))
        assertEquals(listOf(pins[1]), a.zones.zone(zone)!!.requests)
        a.zones.answer(zone, pins[1], accept = true)
        b.groups.applyUpdate(pins[0], a.groups.pendingUpdates(pins[1]).single())
        assertTrue(b.zones.pendingInvites().isEmpty())
        // Bob cannot announce until Alice makes him a moderator.
        assertTrue(runCatching { b.zones.act(zone, ZoneAction.Announce(UUID.randomUUID().toString(), "Hola")) }.isFailure)
        a.zones.act(zone, ZoneAction.Role(pins[1], true))
        meet(a, pins[0], b, pins[1], zone)
        b.zones.act(zone, ZoneAction.Announce(UUID.randomUUID().toString(), "Abrimos a las 9"))
        meet(a, pins[0], b, pins[1], zone)
        assertEquals(listOf("Abrimos a las 9"), a.zones.zone(zone)!!.view.announcements.map { it.text })
        a.zones.expel(zone, pins[1])
        b.groups.applyUpdate(pins[0], a.groups.pendingUpdates(pins[1]).single())
        assertTrue(runCatching { b.zones.act(zone, ZoneAction.Announce(UUID.randomUUID().toString(), "x")) }.isFailure)
        assertTrue(a.zones.sharedWith(pins[1]).isEmpty())
        a.zones.forget(zone)
        assertNull(a.zones.zone(zone))
    }

    @Test fun oldPrivateNotesBecomeAZoneOnlyItsOwnerIsIn() {
        val a = phone(0, "Alice", emptyList())
        a.store.write { db ->
            db.insertOrThrow("private_zones", null, android.content.ContentValues().apply {
                put("id", UUID.randomUUID().toString())
                put("name", "Casa")
                put("created_at_ms", 1L)
                put("notes", ChatCipher.encrypt(db, "x".repeat(3500).encodeToByteArray(), "private-zone", getAsString("id"), "notes"))
            })
        }
        assertEquals(1, a.zones.migrateLegacy())
        val zone = a.zones.zones().single()
        assertEquals("Casa", zone.state.name)
        assertEquals(setOf(pins[0]), zone.state.members)
        assertEquals(3500, zone.view.notes.sumOf { it.text.length })
        assertEquals(0, a.zones.migrateLegacy())
    }
}
