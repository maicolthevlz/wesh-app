package com.wesh.app

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.wesh.app.nexus.GroupState
import com.wesh.app.nexus.ZoneAction
import com.wesh.app.nexus.ZoneCodec
import com.wesh.app.nexus.ZoneLimits
import com.wesh.app.nexus.ZoneOp
import com.wesh.app.nexus.ZoneReplay
import com.wesh.app.nexus.ZoneRole
import com.wesh.app.nexus.ZoneSync
import com.wesh.app.nexus.ZoneView
import java.security.KeyStore
import java.security.PrivateKey
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** A zone as this phone shows it: the group behind it, the replayed log and what waits on the creator. */
internal data class ZoneSummary(
    val state: GroupState,
    val active: Boolean,
    val view: ZoneView,
    val requests: List<String>,
    val ops: Int
)

/**
 * WESH Zones 2.0 storage (WESH NEXT Block E). Membership is the group's, decided only by the zone's
 * creator and delivered over the creator's own verified sessions. The shared content is a signed log
 * ([ZoneCodec]); any member passes it on to any other member over their own verified session, so a
 * member who never met the creator still gets everything, and the content stays when the creator is away.
 */
internal class ChatZones(
    private val chats: ChatStore,
    private val groups: ChatGroups,
    private val identity: () -> Pair<ByteArray, PrivateKey> = ::keystoreIdentity
) {
    companion object {
        /** Decrypted logs, per zone; the Keystore is too slow to open every operation on each replay. */
        private val logs = ConcurrentHashMap<String, MutableList<ZoneOp>>()
        private val lock = Any()
        private val code = Regex("WESH:Z1:([0-9a-f]{64}):([0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12})")
        const val MAX_REQUESTS = 50

        private fun keystoreIdentity(): Pair<ByteArray, PrivateKey> {
            val entry = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                .getEntry("wesh.identity.signing.v1", null) as KeyStore.PrivateKeyEntry
            return entry.certificate.publicKey.encoded to entry.privateKey
        }

        fun inviteCode(admin: String, zone: String) = "WESH:Z1:$admin:$zone"
        fun parseInvite(text: String?): Pair<String, String>? =
            text?.trim()?.let { code.matchEntire(it) }?.let { it.groupValues[1] to it.groupValues[2] }
    }

    class ZoneException(message: String) : Exception(message)

    /** Only a name and a confirmation: the zone starts with its creator and grows by invitation. */
    fun create(name: String, description: String = "", expiresAt: Long = 0): GroupState {
        require(expiresAt == 0L || expiresAt > System.currentTimeMillis()) { "La fecha de cierre ya pasó." }
        val state = groups.create(name, emptySet(), zone = true)
        if (description.isNotBlank() || expiresAt > 0) act(state.id, ZoneAction.Meta(description.trim(), expiresAt))
        return state
    }

    fun zones(): List<ZoneSummary> = groups.groups(zones = true).map { summary(it.state, it.active) }

    fun zone(id: String): ZoneSummary? {
        val state = groups.state(id)?.takeIf { it.zone } ?: return null
        val active = chats.storage.readableDatabase.rawQuery("SELECT active FROM chat_groups WHERE id = ?", arrayOf(id))
            .use { it.moveToFirst() && it.getInt(0) == 1 }
        return summary(state, active)
    }

    private fun summary(state: GroupState, active: Boolean): ZoneSummary {
        val ops = log(state.id)
        val view = synchronized(ops) { ZoneReplay.replay(state.admin, state.members, ops.toList()) }
        val requests = chats.storage.readableDatabase.rawQuery(
            "SELECT requester FROM zone_requests WHERE zone_id = ? ORDER BY requested_at_ms", arrayOf(state.id)
        ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        return ZoneSummary(state, active, view, requests, synchronized(ops) { ops.size })
    }

    /** Signs [action] with this phone's identity and adds it to the zone's log. */
    fun act(zone: String, action: ZoneAction): ZoneOp = synchronized(lock) {
        val state = groups.state(zone)?.takeIf { it.zone } ?: throw ZoneException("La zona ya no está en este teléfono.")
        val (spki, key) = identity()
        val self = selfFingerprint()
        if (self !in state.members) throw ZoneException("Ya no participas en esta zona.")
        val ops = log(zone)
        val view = synchronized(ops) { ZoneReplay.replay(state.admin, state.members, ops.toList()) }
        val now = System.currentTimeMillis()
        if (view.ended(now) && !(self == state.admin && action is ZoneAction.Meta)) throw ZoneException("Esta zona temporal ya terminó.")
        permission(view, self, state.admin, action)?.let { throw ZoneException(it) }
        val (seq, lamport) = synchronized(ops) {
            (ops.filter { it.author == self }.maxOfOrNull { it.seq } ?: 0L) + 1 to (ops.maxOfOrNull { it.lamport } ?: 0L) + 1
        }
        val op = ZoneCodec.sign(zone, seq, lamport, now, action, spki, key)
        check(op.author == self) { "La identidad no coincide con el perfil." }
        chats.write { db -> insert(db, op) }
        synchronized(ops) { ops += op }
        op
    }

    /** The reason an action would be ignored by everyone, so the person is told instead. */
    private fun permission(view: ZoneView, self: String, admin: String, action: ZoneAction): String? {
        val moderates = view.role(self) != ZoneRole.MEMBER
        return when (action) {
            is ZoneAction.Announce, is ZoneAction.Hide -> if (moderates) null else "Solo quien modera la zona puede hacer esto."
            is ZoneAction.Role, is ZoneAction.Meta -> if (self == admin) null else "Solo quien creó la zona puede hacer esto."
            is ZoneAction.NoteRemove -> view.notes.find { it.id == action.note }?.let { if (it.creator == self || moderates) null else "Solo quien creó la nota o modera puede borrarla." }
            is ZoneAction.ListRemove -> view.lists.find { it.id == action.list }?.let { if (it.creator == self || moderates) null else "Solo quien creó la lista o modera puede borrarla." }
            is ZoneAction.PollClose -> view.polls.find { it.id == action.poll }?.let { if (it.creator == self || moderates) null else "Solo quien creó la encuesta o modera puede cerrarla." }
            is ZoneAction.EventRemove -> view.events.find { it.id == action.event }?.let { if (it.creator == self || moderates) null else "Solo quien creó el evento o modera puede quitarlo." }
            is ZoneAction.EventSet -> view.events.find { it.id == action.event }?.let { if (it.creator == self || moderates) null else "Solo quien creó el evento o modera puede cambiarlo." }
            is ZoneAction.Vote -> view.polls.find { it.id == action.poll }?.let { if (it.closed) "La encuesta ya cerró." else null }
            else -> null
        }
    }

    /** Zones this phone and [peer] are both still in, where the log can be exchanged. */
    fun sharedWith(peer: String): List<String> {
        val self = runCatching { selfFingerprint() }.getOrNull() ?: return emptyList()
        return chats.storage.readableDatabase.rawQuery(
            """SELECT z.group_id FROM zones z JOIN chat_groups g ON g.id = z.group_id AND g.active = 1
                JOIN group_members a ON a.group_id = z.group_id AND a.fingerprint = ? AND a.member = 1
                JOIN group_members b ON b.group_id = z.group_id AND b.fingerprint = ? AND b.member = 1""",
            arrayOf(self, peer)
        ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
    }

    fun shares(zone: String, peer: String) = zone in sharedWith(peer)

    fun vector(zone: String): Map<String, Long> = log(zone).let { synchronized(it) { ZoneSync.vector(it) } }

    /** One batch of what [peer] lacks, given the vector it sent. */
    fun missing(zone: String, remote: Map<String, Long>): List<ZoneOp> = log(zone).let { synchronized(it) { ZoneSync.missing(it, remote) } }

    /**
     * Takes operations [peer] passed on. Each is verified on its own, so it does not matter who
     * carried it; only operations by current members, in sequence, are kept. Returns the new ones.
     */
    fun receive(zone: String, peer: String, batch: List<ByteArray>): List<ZoneOp> = synchronized(lock) {
        if (!shares(zone, peer)) return emptyList()
        val state = groups.state(zone) ?: return emptyList()
        val ops = log(zone)
        val accepted = mutableListOf<ZoneOp>()
        val (held, count, ceiling) = synchronized(ops) { Triple(ZoneSync.vector(ops).toMutableMap(), ops.size, ZoneSync.ceiling(ops)) }
        var top = ceiling
        for (bytes in batch) {
            val op = runCatching { ZoneCodec.decode(bytes, zone) }.getOrNull() ?: continue
            val member = op.author in state.members || op.author == state.admin
            if (ZoneSync.accept(op, held[op.author] ?: 0, member, count + accepted.size, top) != ZoneSync.Accept.STORE) continue
            accepted += op
            held[op.author] = op.seq
            top = maxOf(top, op.lamport + 1_000_000L)
        }
        if (accepted.isEmpty()) return emptyList()
        chats.write { db -> accepted.forEach { insert(db, it) } }
        synchronized(ops) { ops += accepted }
        accepted
    }

    /** The vector worth telling [peer]: only authors who still count, which keeps it inside one frame. */
    fun announcement(zone: String): Map<String, Long> {
        val state = groups.state(zone) ?: return emptyMap()
        val keep = state.members + state.admin
        return vector(zone).filterKeys { it in keep }
    }

    /** Stores the code from someone's invitation; the request goes to the creator at the next meeting. */
    fun requestJoin(text: String): String = chats.write { db ->
        val (admin, zone) = parseInvite(text) ?: throw ZoneException("Ese código no es una invitación de WESH.")
        if (admin == selfFingerprint(db)) throw ZoneException("Esa invitación es de una zona tuya.")
        if (groups.state(zone) != null) throw ZoneException("Ya tienes esta zona.")
        if (!verified(db, admin)) throw ZoneException("Antes conecta y verifica a quien creó la zona.")
        db.insertWithOnConflict("zone_invites", null, ContentValues().apply {
            put("zone_id", zone)
            put("admin", admin)
            put("sent", 0)
            put("created_at_ms", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_REPLACE)
        zone
    }

    fun pendingInvites(): List<Pair<String, String>> = chats.storage.readableDatabase.rawQuery(
        "SELECT zone_id, admin FROM zone_invites ORDER BY created_at_ms", null
    ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0) to c.getString(1)) } }

    fun withdrawInvite(zone: String) = chats.write { db -> db.delete("zone_invites", "zone_id = ?", arrayOf(zone)) }

    /** Join requests this phone still has to deliver to [admin]. */
    fun joinsFor(admin: String): List<String> = chats.storage.readableDatabase.rawQuery(
        "SELECT zone_id FROM zone_invites WHERE admin = ? AND sent = 0", arrayOf(admin)
    ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

    fun joinSent(zone: String) = chats.write { db ->
        db.update("zone_invites", ContentValues().apply { put("sent", 1) }, "zone_id = ?", arrayOf(zone))
    }

    /** A verified contact asks to join a zone this phone created. Returns true when it is new. */
    fun onJoinRequest(peer: String, zone: String): Boolean = chats.write { db ->
        val state = groups.state(zone)?.takeIf { it.zone } ?: return@write false
        if (state.admin != selfFingerprint(db) || peer in state.members || !verified(db, peer)) return@write false
        val count = db.rawQuery("SELECT COUNT(*) FROM zone_requests WHERE zone_id = ?", arrayOf(zone)).use { it.moveToFirst(); it.getInt(0) }
        if (count >= MAX_REQUESTS) return@write false
        db.insertWithOnConflict("zone_requests", null, ContentValues().apply {
            put("zone_id", zone)
            put("requester", peer)
            put("requested_at_ms", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_IGNORE) != -1L
    }

    /** The creator lets [requester] in, or turns the request down without telling anyone. */
    fun answer(zone: String, requester: String, accept: Boolean): GroupState? {
        val state = groups.state(zone)?.takeIf { it.zone } ?: throw ZoneException("La zona ya no está en este teléfono.")
        val next = if (accept) groups.change(zone, members = state.members + requester) else null
        chats.write { db -> db.delete("zone_requests", "zone_id = ? AND requester = ?", arrayOf(zone, requester)) }
        return next
    }

    /** Creator only: removes someone from the zone. Their earlier contributions stay in the log. */
    fun expel(zone: String, member: String): GroupState {
        val state = groups.state(zone)?.takeIf { it.zone } ?: throw ZoneException("La zona ya no está en este teléfono.")
        if (member == state.admin) throw ZoneException("Quien creó la zona no puede salir de ella así.")
        return groups.change(zone, members = state.members - member)
    }

    /** Removes the zone and its log from this phone only. */
    fun forget(zone: String) {
        groups.forget(zone)
        logs.remove(zone)
    }

    /**
     * Earlier versions kept zones as private notes on one phone. Each becomes a zone that only its
     * owner is in, with the notes as its first shared note, so nothing is lost and nothing is sent.
     */
    fun migrateLegacy(): Int {
        val rows = chats.storage.readableDatabase.rawQuery("SELECT id, name, notes FROM private_zones ORDER BY created_at_ms", null).use { c ->
            buildList {
                while (c.moveToNext()) add(Triple(c.getString(0), c.getString(1),
                    if (c.isNull(2)) "" else ChatCipher.decrypt(c.getBlob(2), "private-zone", c.getString(0), "notes").decodeToString()))
            }
        }
        rows.forEach { (id, name, notes) ->
            val zone = create(name.trim().take(com.wesh.app.nexus.GroupRules.MAX_NAME).ifBlank { "Mi zona" })
            notes.chunked(ZoneLimits.MAX_NOTE).forEachIndexed { index, part ->
                act(zone.id, ZoneAction.NoteSet(UUID.randomUUID().toString(), if (index == 0) "Notas" else "Notas (${index + 1})", part, ""))
            }
            chats.write { db -> db.delete("private_zones", "id = ?", arrayOf(id)) }
        }
        return rows.size
    }

    private fun log(zone: String): MutableList<ZoneOp> = logs.getOrPut(zone) {
        val db = chats.storage.readableDatabase
        db.rawQuery("SELECT author, seq, op FROM zone_ops WHERE zone_id = ? ORDER BY author, seq", arrayOf(zone)).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val bytes = ChatCipher.decrypt(c.getBlob(2), zone, "${c.getString(0)}:${c.getLong(1)}", "zone-op")
                    runCatching { ZoneCodec.decode(bytes, zone) }.getOrNull()?.let(::add)
                }
            }.toMutableList()
        }
    }

    private fun insert(db: SQLiteDatabase, op: ZoneOp) {
        db.insertOrThrow("zone_ops", null, ContentValues().apply {
            put("zone_id", op.zone)
            put("author", op.author)
            put("seq", op.seq)
            put("lamport", op.lamport)
            put("op", ChatCipher.encrypt(db, op.bytes, op.zone, op.id, "zone-op"))
        })
    }

    private fun selfFingerprint(db: SQLiteDatabase = chats.storage.readableDatabase): String =
        db.rawQuery("SELECT fingerprint FROM local_identity WHERE singleton = 1", null).use {
            if (!it.moveToFirst()) throw ZoneException("Abre tu perfil antes de usar zonas.")
            it.getString(0)
        }

    private fun verified(db: SQLiteDatabase, fingerprint: String): Boolean = db.rawQuery(
        "SELECT 1 FROM contacts WHERE fingerprint = ? AND verified_at_ms IS NOT NULL AND blocked_at_ms IS NULL", arrayOf(fingerprint)
    ).use { it.moveToFirst() }
}
