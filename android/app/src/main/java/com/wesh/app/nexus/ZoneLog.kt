package com.wesh.app.nexus

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec

/**
 * WESH Zones 2.0 (WESH NEXT Block E): the shared content of a zone is a log of small operations,
 * each one signed with its author's existing WESH identity (ECDSA P-256 with SHA-256, the same
 * key that signs relay envelopes). Because every operation carries its own signature, any member
 * can pass the log on to any other member: the zone keeps working when its creator is away.
 *
 * The zone's state is never stored on its own. It is rebuilt by replaying the operations in one
 * total order (Lamport clock, then author, then sequence), so every phone holding the same set of
 * operations shows the same zone. The constructions are standard state-based CRDTs: last-writer-
 * wins registers for notes, events and votes, and a two-phase set for list items whose identifiers
 * are unique (Shapiro et al., "A comprehensive study of Convergent and Commutative Replicated Data
 * Types", 2011). Permissions are checked during replay, so an operation that arrives before the
 * role that allows it still converges once both are present.
 */
object ZoneLimits {
    const val MAX_OPS = 20_000
    const val MAX_OP_BYTES = 7_000
    const val MAX_BATCH_BYTES = 15_000
    const val MAX_AUTHORS = 128
    const val MAX_TITLE = 80
    const val MAX_NOTE = 3_000
    const val MAX_TEXT = 500
    const val MAX_OPTIONS = 12
    const val MAX_LAMPORT = 1L shl 48
    const val MAX_SPKI = 256
    const val MAX_SIGNATURE = 80
}

enum class ZoneRole { MEMBER, MODERATOR, ADMIN }

/** What an operation does. Identifiers of new things are UUIDs chosen by their author. */
sealed interface ZoneAction {
    /** [base] is the id of the version the author was editing, empty for a new note. */
    data class NoteSet(val note: String, val title: String, val text: String, val base: String) : ZoneAction
    data class NoteRemove(val note: String) : ZoneAction
    data class ListCreate(val list: String, val title: String) : ZoneAction
    data class ListRemove(val list: String) : ZoneAction
    data class ItemAdd(val list: String, val item: String, val text: String) : ZoneAction
    data class ItemSet(val item: String, val text: String, val done: Boolean) : ZoneAction
    data class ItemRemove(val item: String) : ZoneAction
    data class PollCreate(val poll: String, val question: String, val options: List<String>, val multiple: Boolean) : ZoneAction
    /** An empty choice withdraws the vote. */
    data class Vote(val poll: String, val choices: Set<Int>) : ZoneAction
    data class PollClose(val poll: String) : ZoneAction
    data class EventSet(val event: String, val title: String, val start: Long, val end: Long, val place: String) : ZoneAction
    data class EventRemove(val event: String) : ZoneAction
    /** 0 no answer, 1 going, 2 maybe, 3 not going. */
    data class Rsvp(val event: String, val answer: Int) : ZoneAction
    data class Announce(val id: String, val text: String) : ZoneAction
    data class Role(val member: String, val moderator: Boolean) : ZoneAction
    /** Hides a zone item or a zone chat message for everyone; [hidden] false shows it again. */
    data class Hide(val target: String, val hidden: Boolean) : ZoneAction
    /** [expiresAt] 0 keeps the zone open; a time ends a temporary zone. */
    data class Meta(val description: String, val expiresAt: Long) : ZoneAction
}

class ZoneOp(
    val zone: String,
    val author: String,
    val seq: Long,
    val lamport: Long,
    val time: Long,
    val action: ZoneAction,
    val bytes: ByteArray
) {
    val id: String get() = "$author:$seq"
    override fun equals(other: Any?) = other is ZoneOp && other.bytes.contentEquals(bytes)
    override fun hashCode() = bytes.contentHashCode()
}

class ZoneFormatException(message: String) : Exception(message)

object ZoneCodec {
    private val domain = "WESH-ZONE-OP-1".toByteArray(Charsets.US_ASCII)
    private val uuid = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    private val fingerprint = Regex("[0-9a-f]{64}")

    fun sign(zone: String, seq: Long, lamport: Long, time: Long, action: ZoneAction, spki: ByteArray, key: PrivateKey): ZoneOp {
        validate(action)
        val signed = encodeSigned(zone, seq, lamport, time, action, spki)
        val signature = Signature.getInstance("SHA256withECDSA").run { initSign(key); update(signed); sign() }
        if (signature.size !in 1..ZoneLimits.MAX_SIGNATURE) fail("Firma inválida.")
        val bytes = ByteArrayOutputStream().apply { write(signed); DataOutputStream(this).apply { writeByte(signature.size); write(signature) } }.toByteArray()
        return decode(bytes, zone)
    }

    /** Parses and verifies an operation for [zone]; throws [ZoneFormatException] for anything else. */
    fun decode(bytes: ByteArray, zone: String): ZoneOp {
        if (bytes.size > ZoneLimits.MAX_OP_BYTES) fail("Operación demasiado grande.")
        try {
            val input = DataInputStream(ByteArrayInputStream(bytes))
            val head = ByteArray(domain.size).also { input.readFully(it) }
            if (!head.contentEquals(domain)) fail("Formato desconocido.")
            val opZone = String(ByteArray(36).also { input.readFully(it) }, Charsets.US_ASCII)
            if (opZone != zone || !uuid.matches(opZone)) fail("La operación es de otra zona.")
            val seq = input.readLong()
            val lamport = input.readLong()
            val time = input.readLong()
            if (seq < 1 || lamport < 1 || lamport >= ZoneLimits.MAX_LAMPORT || time < 0) fail("Contador inválido.")
            val spki = ByteArray(input.readUnsignedShort().also { if (it !in 1..ZoneLimits.MAX_SPKI) fail("Clave inválida.") })
                .also { input.readFully(it) }
            val action = readAction(input)
            validate(action)
            val signedSize = bytes.size - input.available()
            val signature = ByteArray(input.readUnsignedByte().also { if (it !in 1..ZoneLimits.MAX_SIGNATURE) fail("Firma inválida.") })
                .also { input.readFully(it) }
            if (input.available() != 0) fail("Sobran datos.")
            val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki)) as? ECPublicKey ?: fail("Clave inválida.")
            if (key.params.curve.field.fieldSize != 256 || !key.encoded.contentEquals(spki)) fail("La identidad debe ser P-256.")
            val ok = Signature.getInstance("SHA256withECDSA").run { initVerify(key); update(bytes, 0, signedSize); verify(signature) }
            if (!ok) fail("Firma no válida.")
            return ZoneOp(zone, hex(MessageDigest.getInstance("SHA-256").digest(spki)), seq, lamport, time, action, bytes)
        } catch (e: ZoneFormatException) {
            throw e
        } catch (_: EOFException) {
            fail("Operación incompleta.")
        } catch (_: Exception) {
            fail("Operación inválida.")
        }
    }

    private fun encodeSigned(zone: String, seq: Long, lamport: Long, time: Long, action: ZoneAction, spki: ByteArray): ByteArray {
        if (!uuid.matches(zone) || seq < 1 || lamport !in 1 until ZoneLimits.MAX_LAMPORT || time < 0 ||
            spki.size !in 1..ZoneLimits.MAX_SPKI) fail("Operación inválida.")
        return ByteArrayOutputStream().apply {
            write(domain)
            DataOutputStream(this).apply {
                write(zone.toByteArray(Charsets.US_ASCII))
                writeLong(seq); writeLong(lamport); writeLong(time)
                writeShort(spki.size); write(spki)
                writeAction(this, action)
            }
        }.toByteArray().also { if (it.size + ZoneLimits.MAX_SIGNATURE + 1 > ZoneLimits.MAX_OP_BYTES) fail("Operación demasiado grande.") }
    }

    private fun writeAction(out: DataOutputStream, action: ZoneAction) {
        when (action) {
            is ZoneAction.NoteSet -> { out.writeByte(1); id(out, action.note); text(out, action.title); text(out, action.text); text(out, action.base) }
            is ZoneAction.NoteRemove -> { out.writeByte(2); id(out, action.note) }
            is ZoneAction.ListCreate -> { out.writeByte(3); id(out, action.list); text(out, action.title) }
            is ZoneAction.ListRemove -> { out.writeByte(4); id(out, action.list) }
            is ZoneAction.ItemAdd -> { out.writeByte(5); id(out, action.list); id(out, action.item); text(out, action.text) }
            is ZoneAction.ItemSet -> { out.writeByte(6); id(out, action.item); text(out, action.text); out.writeBoolean(action.done) }
            is ZoneAction.ItemRemove -> { out.writeByte(7); id(out, action.item) }
            is ZoneAction.PollCreate -> {
                out.writeByte(8); id(out, action.poll); text(out, action.question)
                out.writeByte(action.options.size); action.options.forEach { text(out, it) }; out.writeBoolean(action.multiple)
            }
            is ZoneAction.Vote -> { out.writeByte(9); id(out, action.poll); out.writeByte(action.choices.size); action.choices.sorted().forEach { out.writeByte(it) } }
            is ZoneAction.PollClose -> { out.writeByte(10); id(out, action.poll) }
            is ZoneAction.EventSet -> {
                out.writeByte(11); id(out, action.event); text(out, action.title); out.writeLong(action.start); out.writeLong(action.end); text(out, action.place)
            }
            is ZoneAction.EventRemove -> { out.writeByte(12); id(out, action.event) }
            is ZoneAction.Rsvp -> { out.writeByte(13); id(out, action.event); out.writeByte(action.answer) }
            is ZoneAction.Announce -> { out.writeByte(14); id(out, action.id); text(out, action.text) }
            is ZoneAction.Role -> { out.writeByte(15); out.write(action.member.toByteArray(Charsets.US_ASCII)); out.writeBoolean(action.moderator) }
            is ZoneAction.Hide -> { out.writeByte(16); id(out, action.target); out.writeBoolean(action.hidden) }
            is ZoneAction.Meta -> { out.writeByte(17); text(out, action.description); out.writeLong(action.expiresAt) }
        }
    }

    private fun readAction(input: DataInputStream): ZoneAction = when (input.readUnsignedByte()) {
        1 -> ZoneAction.NoteSet(readId(input), readText(input), readText(input), readText(input))
        2 -> ZoneAction.NoteRemove(readId(input))
        3 -> ZoneAction.ListCreate(readId(input), readText(input))
        4 -> ZoneAction.ListRemove(readId(input))
        5 -> ZoneAction.ItemAdd(readId(input), readId(input), readText(input))
        6 -> ZoneAction.ItemSet(readId(input), readText(input), readBoolean(input))
        7 -> ZoneAction.ItemRemove(readId(input))
        8 -> ZoneAction.PollCreate(readId(input), readText(input),
            List(input.readUnsignedByte().also { if (it > ZoneLimits.MAX_OPTIONS) fail("Demasiadas opciones.") }) { readText(input) },
            readBoolean(input))
        9 -> ZoneAction.Vote(readId(input), List(input.readUnsignedByte().also { if (it > ZoneLimits.MAX_OPTIONS) fail("Voto inválido.") }) {
            input.readUnsignedByte() }.also { if (it.toSet().size != it.size || it != it.sorted()) fail("Voto inválido.") }.toSet())
        10 -> ZoneAction.PollClose(readId(input))
        11 -> ZoneAction.EventSet(readId(input), readText(input), input.readLong(), input.readLong(), readText(input))
        12 -> ZoneAction.EventRemove(readId(input))
        13 -> ZoneAction.Rsvp(readId(input), input.readUnsignedByte())
        14 -> ZoneAction.Announce(readId(input), readText(input))
        15 -> ZoneAction.Role(String(ByteArray(64).also { input.readFully(it) }, Charsets.US_ASCII), readBoolean(input))
        16 -> ZoneAction.Hide(readId(input), readBoolean(input))
        17 -> ZoneAction.Meta(readText(input), input.readLong())
        else -> fail("Tipo de operación desconocido.")
    }

    /** Field limits, checked both when signing and when reading. */
    fun validate(action: ZoneAction) {
        fun title(s: String) = check(s.trim().length in 1..ZoneLimits.MAX_TITLE && s.none(Char::isISOControl))
        fun short(s: String, allowEmpty: Boolean = false) =
            check((allowEmpty || s.isNotBlank()) && s.length <= ZoneLimits.MAX_TEXT && s.none { it.isISOControl() && it != '\n' })
        fun ids(vararg values: String) = values.forEach { check(uuid.matches(it)) }
        try {
            when (action) {
                is ZoneAction.NoteSet -> {
                    ids(action.note); title(action.title)
                    check(action.text.length <= ZoneLimits.MAX_NOTE && action.text.none { it.isISOControl() && it != '\n' && it != '\t' })
                    check(action.base.isEmpty() || action.base.matches(Regex("[0-9a-f]{64}:[1-9][0-9]{0,15}")))
                }
                is ZoneAction.NoteRemove -> ids(action.note)
                is ZoneAction.ListCreate -> { ids(action.list); title(action.title) }
                is ZoneAction.ListRemove -> ids(action.list)
                is ZoneAction.ItemAdd -> { ids(action.list, action.item); short(action.text) }
                is ZoneAction.ItemSet -> { ids(action.item); short(action.text) }
                is ZoneAction.ItemRemove -> ids(action.item)
                is ZoneAction.PollCreate -> {
                    ids(action.poll); title(action.question)
                    check(action.options.size in 2..ZoneLimits.MAX_OPTIONS)
                    action.options.forEach(::title)
                    check(action.options.map { it.trim().lowercase() }.toSet().size == action.options.size)
                }
                is ZoneAction.Vote -> { ids(action.poll); check(action.choices.size <= ZoneLimits.MAX_OPTIONS && action.choices.all { it in 0 until ZoneLimits.MAX_OPTIONS }) }
                is ZoneAction.PollClose -> ids(action.poll)
                is ZoneAction.EventSet -> {
                    ids(action.event); title(action.title); short(action.place, allowEmpty = true)
                    check(action.start > 0 && action.end >= action.start && action.end - action.start <= 31L * 24 * 3_600_000)
                }
                is ZoneAction.EventRemove -> ids(action.event)
                is ZoneAction.Rsvp -> { ids(action.event); check(action.answer in 0..3) }
                is ZoneAction.Announce -> { ids(action.id); short(action.text) }
                is ZoneAction.Role -> check(fingerprint.matches(action.member))
                is ZoneAction.Hide -> ids(action.target)
                is ZoneAction.Meta -> { short(action.description, allowEmpty = true); check(action.expiresAt >= 0) }
            }
        } catch (_: IllegalStateException) {
            fail("Contenido de la operación inválido.")
        }
    }

    private fun id(out: DataOutputStream, value: String) = out.write(value.toByteArray(Charsets.US_ASCII).also { check(it.size == 36) })
    private fun readId(input: DataInputStream) = String(ByteArray(36).also { input.readFully(it) }, Charsets.US_ASCII)
    private fun readBoolean(input: DataInputStream) = when (input.readUnsignedByte()) { 0 -> false; 1 -> true; else -> fail("Valor inválido.") }

    private fun text(out: DataOutputStream, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        if (bytes.size > 0xFFFF) fail("Texto demasiado largo.")
        out.writeShort(bytes.size); out.write(bytes)
    }

    private fun readText(input: DataInputStream): String {
        val bytes = ByteArray(input.readUnsignedShort()).also { input.readFully(it) }
        return Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
    }

    fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    private fun fail(message: String): Nothing = throw ZoneFormatException(message)
}

/** The zone as everyone sees it after replaying its log. */
data class ZoneView(
    val roles: Map<String, ZoneRole>,
    val description: String,
    val expiresAt: Long,
    val notes: List<Note>,
    val lists: List<TaskList>,
    val polls: List<Poll>,
    val events: List<Event>,
    val announcements: List<Announcement>,
    val hidden: Set<String>
) {
    data class Note(val id: String, val title: String, val text: String, val creator: String, val editor: String,
        val version: String, val updatedAt: Long, val previous: Conflict?)
    /** The text that a concurrent edit replaced, kept so nobody's words disappear silently. */
    data class Conflict(val editor: String, val text: String)
    data class TaskList(val id: String, val title: String, val creator: String, val items: List<Item>)
    data class Item(val id: String, val text: String, val done: Boolean, val author: String)
    data class Poll(val id: String, val question: String, val options: List<String>, val multiple: Boolean,
        val creator: String, val closed: Boolean, val votes: Map<String, Set<Int>>) {
        fun tally(): List<Int> = options.indices.map { option -> votes.values.count { option in it } }
    }
    data class Event(val id: String, val title: String, val start: Long, val end: Long, val place: String,
        val creator: String, val answers: Map<String, Int>)
    data class Announcement(val id: String, val text: String, val author: String, val time: Long)

    fun role(member: String) = roles[member] ?: ZoneRole.MEMBER
    fun ended(now: Long) = expiresAt in 1..now
}

object ZoneReplay {
    val order: Comparator<ZoneOp> = compareBy<ZoneOp>({ it.lamport }, { it.author }, { it.seq })

    /**
     * Rebuilds the zone from [ops]. [admin] is the zone's creator; only current [members] and the
     * admin count. Operations that their author was not allowed to make at that point are skipped.
     */
    fun replay(admin: String, members: Set<String>, ops: Collection<ZoneOp>): ZoneView {
        val roles = mutableMapOf(admin to ZoneRole.ADMIN)
        var description = ""
        var expiresAt = 0L
        class NoteState(val creator: String, var title: String, var text: String, var editor: String, var version: String,
            var time: Long, var previous: ZoneView.Conflict?)
        val notes = linkedMapOf<String, NoteState>()
        val removedNotes = mutableSetOf<String>()
        class ListState(val title: String, val creator: String)
        val lists = linkedMapOf<String, ListState>()
        val removedLists = mutableSetOf<String>()
        class ItemState(val list: String, val author: String, var text: String, var done: Boolean)
        val items = linkedMapOf<String, ItemState>()
        val removedItems = mutableSetOf<String>()
        class PollState(val action: ZoneAction.PollCreate, val creator: String, var closed: Boolean, val votes: MutableMap<String, Set<Int>>)
        val polls = linkedMapOf<String, PollState>()
        class EventState(val creator: String, var action: ZoneAction.EventSet, val answers: MutableMap<String, Int>)
        val events = linkedMapOf<String, EventState>()
        val removedEvents = mutableSetOf<String>()
        val announcements = mutableListOf<ZoneView.Announcement>()
        val seenIds = mutableSetOf<String>()
        val hidden = mutableSetOf<String>()

        fun moderates(author: String) = roles[author] == ZoneRole.ADMIN || roles[author] == ZoneRole.MODERATOR
        fun fresh(id: String) = seenIds.add(id)

        for (op in ops.filter { it.author == admin || it.author in members }.sortedWith(order)) {
            val author = op.author
            if (expiresAt in 1..op.time && !(author == admin && op.action is ZoneAction.Meta)) continue
            when (val a = op.action) {
                is ZoneAction.NoteSet -> {
                    val note = notes[a.note]
                    if (note == null) {
                        if (a.note !in removedNotes && fresh(a.note))
                            notes[a.note] = NoteState(author, a.title.trim(), a.text, author, op.id, op.time, null)
                    } else {
                        val clean = a.base == note.version
                        note.previous = if (clean || note.text == a.text) null else ZoneView.Conflict(note.editor, note.text)
                        note.title = a.title.trim(); note.text = a.text; note.editor = author; note.version = op.id; note.time = op.time
                    }
                }
                is ZoneAction.NoteRemove -> notes[a.note]?.takeIf { it.creator == author || moderates(author) }?.let {
                    notes.remove(a.note); removedNotes += a.note
                }
                is ZoneAction.ListCreate -> if (a.list !in removedLists && fresh(a.list)) lists[a.list] = ListState(a.title.trim(), author)
                is ZoneAction.ListRemove -> lists[a.list]?.takeIf { it.creator == author || moderates(author) }?.let {
                    lists.remove(a.list); removedLists += a.list
                }
                is ZoneAction.ItemAdd -> if (a.list in lists && a.item !in removedItems && fresh(a.item))
                    items[a.item] = ItemState(a.list, author, a.text.trim(), false)
                is ZoneAction.ItemSet -> items[a.item]?.let { it.text = a.text.trim(); it.done = a.done }
                is ZoneAction.ItemRemove -> if (items.remove(a.item) != null) removedItems += a.item
                is ZoneAction.PollCreate -> if (fresh(a.poll)) polls[a.poll] = PollState(a, author, false, linkedMapOf())
                is ZoneAction.Vote -> polls[a.poll]?.takeIf { !it.closed }?.let { poll ->
                    val valid = a.choices.all { it < poll.action.options.size } && (poll.action.multiple || a.choices.size <= 1)
                    if (valid) { if (a.choices.isEmpty()) poll.votes.remove(author) else poll.votes[author] = a.choices }
                }
                is ZoneAction.PollClose -> polls[a.poll]?.takeIf { it.creator == author || moderates(author) }?.closed = true
                is ZoneAction.EventSet -> {
                    val event = events[a.event]
                    if (event == null) { if (a.event !in removedEvents && fresh(a.event)) events[a.event] = EventState(author, a, linkedMapOf()) }
                    else if (event.creator == author || moderates(author)) event.action = a
                }
                is ZoneAction.EventRemove -> events[a.event]?.takeIf { it.creator == author || moderates(author) }?.let {
                    events.remove(a.event); removedEvents += a.event
                }
                is ZoneAction.Rsvp -> events[a.event]?.let { if (a.answer == 0) it.answers.remove(author) else it.answers[author] = a.answer }
                is ZoneAction.Announce -> if (moderates(author) && fresh(a.id)) announcements += ZoneView.Announcement(a.id, a.text.trim(), author, op.time)
                is ZoneAction.Role -> if (author == admin && a.member != admin) {
                    if (a.moderator) roles[a.member] = ZoneRole.MODERATOR else roles.remove(a.member)
                }
                is ZoneAction.Hide -> if (moderates(author)) { if (a.hidden) hidden += a.target else hidden -= a.target }
                is ZoneAction.Meta -> if (author == admin) { description = a.description.trim(); expiresAt = a.expiresAt }
            }
        }
        val current = members + admin
        return ZoneView(
            roles = roles.filterKeys { it in current },
            description = description,
            expiresAt = expiresAt,
            notes = notes.map { (id, n) -> ZoneView.Note(id, n.title, n.text, n.creator, n.editor, n.version, n.time, n.previous) }
                .filter { it.id !in hidden }.sortedByDescending { it.updatedAt },
            lists = lists.filterKeys { it !in hidden }.map { (id, l) ->
                ZoneView.TaskList(id, l.title, l.creator, items.filter { it.value.list == id && it.key !in hidden }
                    .map { (itemId, i) -> ZoneView.Item(itemId, i.text, i.done, i.author) })
            },
            polls = polls.filterKeys { it !in hidden }.map { (id, p) ->
                ZoneView.Poll(id, p.action.question.trim(), p.action.options.map(String::trim), p.action.multiple, p.creator, p.closed,
                    p.votes.filterKeys { it in current })
            },
            events = events.filterKeys { it !in hidden }.map { (id, e) ->
                ZoneView.Event(id, e.action.title.trim(), e.action.start, e.action.end, e.action.place.trim(), e.creator,
                    e.answers.filterKeys { it in current })
            }.sortedBy { it.start },
            announcements = announcements.filter { it.id !in hidden }.sortedByDescending { it.time },
            hidden = hidden
        )
    }
}

/** Anti-entropy: each phone says how far it has each author's log, and gets only what it lacks. */
object ZoneSync {
    enum class Accept { STORE, DUPLICATE, GAP, REJECT }

    /** Highest contiguous sequence held per author. */
    fun vector(ops: Collection<ZoneOp>): Map<String, Long> = ops.groupBy { it.author }.mapValues { (_, list) ->
        var next = 1L
        list.map { it.seq }.toSortedSet().forEach { if (it == next) next++ }
        next - 1
    }

    /** Operations [remote] lacks, oldest first per author, cut to one batch of at most [budget] bytes. */
    fun missing(local: Collection<ZoneOp>, remote: Map<String, Long>, budget: Int = ZoneLimits.MAX_BATCH_BYTES): List<ZoneOp> {
        val out = mutableListOf<ZoneOp>()
        var used = 0
        for (op in local.filter { it.seq > (remote[it.author] ?: 0) }.sortedWith(compareBy({ it.seq }, { it.author }))) {
            if (used + op.bytes.size + 2 > budget) break
            out += op; used += op.bytes.size + 2
        }
        return out
    }

    /** Whether [remote] holds something [local] does not, so it is worth asking. */
    fun behind(local: Map<String, Long>, remote: Map<String, Long>) = remote.any { (author, seq) -> seq > (local[author] ?: 0) }

    /**
     * Decides what to do with a verified operation. Only the next operation of each author is
     * stored, so a gap is filled in order by the next exchange.
     */
    fun accept(op: ZoneOp, held: Long, member: Boolean, stored: Int, lamportCeiling: Long): Accept = when {
        op.seq <= held -> Accept.DUPLICATE
        !member -> Accept.REJECT
        op.seq != held + 1 -> Accept.GAP
        stored >= ZoneLimits.MAX_OPS -> Accept.REJECT
        op.lamport > lamportCeiling -> Accept.REJECT
        else -> Accept.STORE
    }

    /** Lamport ceiling: a member cannot push the clock arbitrarily far ahead of what the zone has seen. */
    fun ceiling(ops: Collection<ZoneOp>): Long = (ops.maxOfOrNull { it.lamport } ?: 0L) + 1_000_000L
}
