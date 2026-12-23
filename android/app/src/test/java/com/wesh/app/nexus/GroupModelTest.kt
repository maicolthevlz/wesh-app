package com.wesh.app.nexus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupModelTest {
    private val a = "a".repeat(64)
    private val b = "b".repeat(64)
    private val c = "c".repeat(64)
    private val d = "d".repeat(64)
    private val id = "00000000-0000-4000-8000-000000000001"
    private val everyone: (String) -> Boolean = { true }

    @Test fun createIncludesAdminAndValidates() {
        val group = GroupRules.create(id, " Familia ", a, setOf(b, c))
        assertEquals(setOf(a, b, c), group.members)
        assertEquals("Familia", group.name)
        assertTrue(runCatching { GroupRules.create(id, "", a, setOf(b)) }.isFailure)
        assertTrue(runCatching { GroupRules.create(id, "x", a, emptySet()) }.isFailure)
        assertTrue(runCatching { GroupRules.create("nope", "x", a, setOf(b)) }.isFailure)
        assertTrue(runCatching { GroupRules.create(id, "x".repeat(41), a, setOf(b)) }.isFailure)
        val many = (0 until 32).map { "%064x".format(it + 100) }.toSet()
        assertTrue(runCatching { GroupRules.create(id, "x", a, many) }.isFailure)
    }

    @Test fun zonesMayStartWithOnlyTheirCreatorAndNeverChangeKind() {
        val zone = GroupRules.create(id, "Barrio", a, emptySet(), zone = true)
        assertEquals(setOf(a), zone.members)
        assertTrue(runCatching { GroupRules.create(id, "Grupo", a, emptySet()) }.isFailure)
        assertTrue(runCatching { GroupRules.create(id, "x", a, setOf(b), channel = true, zone = true) }.isFailure)
        val grown = GroupRules.change(zone, a, members = setOf(b, c))
        assertTrue(grown.zone)
        assertEquals(GroupRules.Decision.APPLY, GroupRules.accept(null, grown, a, b, everyone))
        val asGroup = grown.copy(version = 3, zone = false)
        assertEquals(GroupRules.Decision.REJECT, GroupRules.accept(grown, asGroup, a, b, everyone))
        assertEquals(setOf(a), GroupRules.change(grown, a, members = emptySet()).members)
    }

    @Test fun onlyAdminChangesGroup() {
        val group = GroupRules.create(id, "Familia", a, setOf(b))
        val next = GroupRules.change(group, a, members = setOf(b, c))
        assertEquals(2, next.version)
        assertEquals(setOf(a, b, c), next.members)
        assertTrue(runCatching { GroupRules.change(group, b, name = "Otro") }.isFailure)
        assertTrue(a in GroupRules.change(group, a, members = setOf(b)).members)
    }

    @Test fun membershipComesOnlyFromAdminAndMovesForward() {
        val v1 = GroupRules.create(id, "Familia", a, setOf(b, c))
        val v2 = GroupRules.change(v1, a, members = setOf(b, c, d))
        assertEquals(GroupRules.Decision.APPLY, GroupRules.accept(null, v1, a, b, everyone))
        assertEquals(GroupRules.Decision.REJECT, GroupRules.accept(null, v1, c, b, everyone))
        assertEquals(GroupRules.Decision.REJECT, GroupRules.accept(null, v1, a, b) { it != a })
        assertEquals(GroupRules.Decision.APPLY, GroupRules.accept(v1, v2, a, b, everyone))
        assertEquals(GroupRules.Decision.IGNORE, GroupRules.accept(v2, v1, a, b, everyone))
        assertEquals(GroupRules.Decision.IGNORE, GroupRules.accept(v2, v2, a, b, everyone))
        assertEquals(GroupRules.Decision.IGNORE, GroupRules.accept(null, v1, a, d, everyone))
        val hijack = v2.copy(admin = c, version = 9)
        assertEquals(GroupRules.Decision.REJECT, GroupRules.accept(v2, hijack, c, b, everyone))
    }

    @Test fun removedMemberStopsReceivingAndSending() {
        val v1 = GroupRules.create(id, "Familia", a, setOf(b, c))
        val v2 = GroupRules.change(v1, a, members = setOf(b))
        assertTrue(GroupRules.acceptMessage(v1, c, b))
        assertFalse(GroupRules.acceptMessage(v2, c, b))
        assertFalse(GroupRules.acceptMessage(v2, a, c))
        assertFalse(GroupRules.acceptMessage(null, a, b))
        assertFalse(GroupRules.acceptMessage(v2, b, b))
    }

    @Test fun recipientsSplitByContact() {
        val group = GroupRules.create(id, "Familia", a, setOf(b, c, d))
        val (reach, miss) = GroupRules.recipients(group, b) { it != d }
        assertEquals(listOf(a, c), reach)
        assertEquals(listOf(d), miss)
    }

    @Test fun channelHasOneVoiceAndHidesSubscribers() {
        val channel = GroupRules.create(id, "Noticias", a, setOf(b, c), channel = true)
        assertTrue(GroupRules.canPost(channel, a))
        assertFalse(GroupRules.canPost(channel, b))
        assertTrue(GroupRules.acceptMessage(channel, a, b))
        assertFalse(GroupRules.acceptMessage(channel, c, b))
        assertEquals(setOf(a, b), GroupRules.viewFor(channel, b).members)
        val view = GroupRules.viewFor(channel, b)
        assertEquals(GroupRules.Decision.APPLY, GroupRules.accept(null, view, a, b, everyone))
        val flipped = GroupRules.change(GroupRules.create(id, "Noticias", a, setOf(b)), a)
        assertEquals(GroupRules.Decision.REJECT, GroupRules.accept(view, flipped, a, b, everyone))
        val many = (0 until 256).map { "%064x".format(it + 1000) }.toSet()
        assertEquals(257, GroupRules.create(id, "Grande", a, many, channel = true).members.size)
        assertTrue(runCatching { GroupRules.create(id, "Grande", a, many + "f".repeat(64), channel = true) }.isFailure)
    }
}
