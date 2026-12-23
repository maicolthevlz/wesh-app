package com.wesh.app

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.wesh.app.nexus.GroupRules
import com.wesh.app.nexus.GroupState
import java.util.UUID

internal data class GroupSummary(
    val state: GroupState,
    val active: Boolean,
    val lastTime: Long?,
    /** 0 muted until undone, a time muted until then, null not muted. */
    val mutedUntil: Long? = null
)

internal data class GroupChatMessage(
    val id: String,
    val sender: String,
    val body: String,
    val outgoing: Boolean,
    val time: Long,
    /** For outgoing messages: how many members got it, out of how many it was sent to. */
    val delivered: Int,
    val recipients: Int,
    /** WESH Air 1: the file this message carries, if any. */
    val file: SwarmFileInfo? = null
)

/** A group file as this phone holds it: [received] of [chunks] chunks are here. */
internal data class SwarmFileInfo(val root: String, val mime: String, val size: Long, val state: String, val received: Int, val chunks: Int)

internal data class GroupSend(val message: GroupChatMessage, val unreachable: List<String>)

/**
 * WESH Groups 1 storage (WESH NEXT Block C). A group never adds trust: membership only arrives from
 * the admin over the admin's own verified session, messages only arrive from current members over
 * their own sessions, and this phone only sends to members who are also its verified contacts.
 */
internal class ChatGroups(private val chats: ChatStore) {
    private val idPattern = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

    fun create(name: String, members: Set<String>, channel: Boolean = false, zone: Boolean = false): GroupState = chats.write { db ->
        val self = self(db)
        require((zone || members.isNotEmpty()) && members.all { contact(db, it) }) { "Elige solo contactos verificados." }
        val state = GroupRules.create(UUID.randomUUID().toString(), name, self, members, channel, zone)
        db.insertOrThrow("chat_groups", null, ContentValues().apply {
            put("id", state.id)
            put("version", state.version)
            put("name", sealName(db, state))
            put("admin", state.admin)
            put("kind", if (channel) "channel" else "group")
            put("created_at_ms", System.currentTimeMillis())
        })
        if (zone) db.insertOrThrow("zones", null, ContentValues().apply {
            put("group_id", state.id)
            put("created_at_ms", System.currentTimeMillis())
        })
        writeMembers(db, state, self)
        state
    }

    /** Admin only: rename or change the member list. Removed members are told once, then forgotten. */
    fun change(group: String, name: String? = null, members: Set<String>? = null): GroupState = chats.write { db ->
        val self = self(db)
        val current = read(db, group) ?: error("El grupo no existe.")
        val added = members.orEmpty() - current.members
        require(added.all { contact(db, it) }) { "Elige solo contactos verificados." }
        val next = GroupRules.change(current, self, name ?: current.name, members ?: current.members)
        db.update("chat_groups", ContentValues().apply {
            put("version", next.version)
            put("name", sealName(db, next))
        }, "id = ?", arrayOf(group))
        writeMembers(db, next, self)
        next
    }

    /** Removes the group and its history from this phone only. */
    fun forget(group: String) = chats.write { db -> db.delete("chat_groups", "id = ?", arrayOf(group)) }

    /** Groups and channels for the chat list; zones live in the Zones tab, so [zones] picks them instead. */
    fun groups(zones: Boolean = false): List<GroupSummary> {
        val db = chats.storage.readableDatabase
        val filter = if (zones) "EXISTS" else "NOT EXISTS"
        val ids = db.rawQuery("""SELECT id, active, muted_until_ms FROM chat_groups g
                WHERE $filter (SELECT 1 FROM zones z WHERE z.group_id = g.id) ORDER BY created_at_ms DESC, id""", null).use { c ->
            buildList { while (c.moveToNext()) add(Triple(c.getString(0), c.getInt(1) == 1, if (c.isNull(2)) null else c.getLong(2))) }
        }
        return ids.mapNotNull { (id, active, muted) ->
            val state = read(db, id) ?: return@mapNotNull null
            val last = db.rawQuery("SELECT MAX(recorded_at_ms) FROM group_messages WHERE group_id = ?", arrayOf(id))
                .use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }
            GroupSummary(state, active, last, muted)
        }
    }

    /** [until] 0 mutes until undone, a time mutes until then, null unmutes. Only this phone knows. */
    fun setMuted(group: String, until: Long?) {
        require(until == null || until == 0L || until > System.currentTimeMillis())
        chats.write { db ->
            val changed = db.update("chat_groups", ContentValues().apply { if (until == null) putNull("muted_until_ms") else put("muted_until_ms", until) },
                "id = ?", arrayOf(group))
            check(changed == 1) { "El grupo ya no está en este teléfono." }
        }
    }

    fun muted(group: String, now: Long = System.currentTimeMillis()): Boolean =
        chats.storage.readableDatabase.rawQuery("SELECT muted_until_ms FROM chat_groups WHERE id = ?", arrayOf(group)).use {
            it.moveToFirst() && !it.isNull(0) && it.getLong(0).let { until -> until == 0L || until > now }
        }

    fun state(group: String): GroupState? = read(chats.storage.readableDatabase, group)

    /** [attach] runs inside the same transaction once the message exists, for a file it carries. */
    fun send(group: String, body: String, attach: ((SQLiteDatabase, String) -> Unit)? = null): GroupSend = chats.write { db ->
        val bytes = body.encodeToByteArray(throwOnInvalidSequence = true)
        require(body.isNotBlank() && bytes.size <= 4096)
        val self = self(db)
        val state = read(db, group)
        require(state != null && active(db, group) && self in state.members) { "Ya no eres parte de este grupo." }
        require(GroupRules.canPost(state, self)) { "En un canal solo publica quien lo creó." }
        val (reach, miss) = GroupRules.recipients(state, self) { contact(db, it) }
        val id = UUID.randomUUID().toString()
        val time = System.currentTimeMillis()
        insertMessage(db, group, id, self, "outgoing", bytes, time)
        attach?.invoke(db, id)
        reach.forEach { recipient ->
            db.insertOrThrow("group_outbox", null, ContentValues().apply {
                put("group_id", group)
                put("message_id", id)
                put("recipient", recipient)
                put("updated_at_ms", time)
            })
        }
        GroupSend(GroupChatMessage(id, self, body, true, time, 0, reach.size), miss)
    }

    fun messages(group: String): List<GroupChatMessage> {
        val db = chats.storage.readableDatabase
        return db.rawQuery(
            """SELECT m.id, m.sender, m.direction, m.body, m.recorded_at_ms,
                    (SELECT COUNT(*) FROM group_outbox o WHERE o.group_id = m.group_id AND o.message_id = m.id AND o.state = 'delivered'),
                    (SELECT COUNT(*) FROM group_outbox o WHERE o.group_id = m.group_id AND o.message_id = m.id),
                    c.root, c.mime, c.size, c.state, c.have
                FROM group_messages m
                LEFT JOIN swarm_shares s ON s.group_id = m.group_id AND s.message_id = m.id
                LEFT JOIN swarm_content c ON c.root = s.root
                WHERE m.group_id = ? ORDER BY m.recorded_at_ms, m.id""",
            arrayOf(group)
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val direction = c.getString(2)
                    val body = ChatCipher.decrypt(c.getBlob(3), group, id, "group-$direction").decodeToString()
                    val file = if (c.isNull(7)) null else fileInfo(c.getBlob(7), c.getString(8), c.getLong(9), c.getString(10),
                        if (c.isNull(11)) null else c.getBlob(11))
                    add(GroupChatMessage(id, c.getString(1), body, direction == "outgoing", c.getLong(4), c.getInt(5), c.getInt(6), file))
                }
            }
        }
    }

    /** Membership updates this phone, as admin, still owes [peer]. */
    fun pendingUpdates(peer: String): List<WeshPacket.GroupUpdate> {
        val db = chats.storage.readableDatabase
        val self = self(db)
        val ids = db.rawQuery(
            """SELECT g.id FROM chat_groups g JOIN group_members m ON m.group_id = g.id
                WHERE g.admin = ? AND m.fingerprint = ? AND m.acked_version < g.version""",
            arrayOf(self, peer)
        ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        return ids.mapNotNull { id ->
            read(db, id)?.let { GroupRules.viewFor(it, peer) }?.let {
                WeshPacket.GroupUpdate(it.id, it.version, it.name, it.admin, it.members.sorted(), it.channel, it.zone)
            }
        }
    }

    fun updateAcknowledged(peer: String, group: String, version: Long) = chats.write { db ->
        db.execSQL(
            "UPDATE group_members SET acked_version = MAX(acked_version, ?) WHERE group_id = ? AND fingerprint = ?",
            arrayOf<Any>(version, group, peer)
        )
        db.execSQL(
            """DELETE FROM group_members WHERE group_id = ? AND member = 0
                AND acked_version >= (SELECT version FROM chat_groups WHERE id = ?)""",
            arrayOf<Any>(group, group)
        )
    }

    /**
     * Applies an update from [peer]. Returns the version to acknowledge, or null when the update must
     * be ignored without an answer because it did not come from the group's admin.
     */
    fun applyUpdate(peer: String, packet: WeshPacket.GroupUpdate): Long? = chats.write { db ->
        if (!idPattern.matches(packet.group)) return@write null
        val self = self(db)
        val incoming = GroupState(packet.group, packet.version, packet.name.trim(), packet.admin, packet.members.toSet(), packet.channel, packet.zone)
        if (incoming.members.size != packet.members.size) return@write null
        val current = read(db, packet.group)
        when (GroupRules.accept(current, incoming, peer, self) { contact(db, it) }) {
            GroupRules.Decision.REJECT -> null
            GroupRules.Decision.IGNORE -> current?.version ?: packet.version
            GroupRules.Decision.APPLY -> {
                val values = ContentValues().apply {
                    put("version", incoming.version)
                    put("name", sealName(db, incoming))
                    put("admin", incoming.admin)
                    put("active", if (self in incoming.members) 1 else 0)
                }
                if (current == null) {
                    values.put("id", incoming.id)
                    values.put("kind", if (incoming.channel) "channel" else "group")
                    values.put("created_at_ms", System.currentTimeMillis())
                    db.insertOrThrow("chat_groups", null, values)
                    if (incoming.zone) db.insertOrThrow("zones", null, ContentValues().apply {
                        put("group_id", incoming.id)
                        put("created_at_ms", System.currentTimeMillis())
                    })
                    db.delete("zone_invites", "zone_id = ?", arrayOf(incoming.id))
                } else db.update("chat_groups", values, "id = ?", arrayOf(incoming.id))
                db.delete("group_members", "group_id = ?", arrayOf(incoming.id))
                incoming.members.forEach { member ->
                    db.insertOrThrow("group_members", null, ContentValues().apply {
                        put("group_id", incoming.id)
                        put("fingerprint", member)
                    })
                }
                incoming.version
            }
        }
    }

    /** Group messages still owed to [peer] in groups both of them are still in. */
    fun pendingMessages(peer: String, files: Boolean = true): List<WeshPacket> {
        val db = chats.storage.readableDatabase
        return db.rawQuery(
            """SELECT o.group_id, o.message_id, m.body, c.root, c.size, c.mime FROM group_outbox o
                JOIN group_messages m ON m.group_id = o.group_id AND m.id = o.message_id
                LEFT JOIN swarm_shares s ON s.group_id = o.group_id AND s.message_id = o.message_id
                LEFT JOIN swarm_content c ON c.root = s.root
                JOIN chat_groups g ON g.id = o.group_id AND g.active = 1
                JOIN group_members gm ON gm.group_id = o.group_id AND gm.fingerprint = o.recipient AND gm.member = 1
                WHERE o.recipient = ? AND o.state = 'pending'
                ORDER BY m.recorded_at_ms, m.id LIMIT 64""",
            arrayOf(peer)
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val group = c.getString(0)
                    val id = c.getString(1)
                    val body = ChatCipher.decrypt(c.getBlob(2), group, id, "group-outgoing").decodeToString()
                    if (c.isNull(3)) add(WeshPacket.GroupMessage(group, id, body))
                    else if (files) add(WeshPacket.GroupFile(group, id, c.getBlob(3), c.getLong(4), c.getString(5), body))
                }
            }
        }
    }

    /** Stores a message from [peer]. True means "acknowledge it" (new or already stored). */
    /** Stores a member's message. [onFresh] runs only the first time this message is stored. */
    fun receive(peer: String, packet: WeshPacket.GroupMessage, onFresh: () -> Unit = {}): Boolean =
        receive(peer, packet.group, packet.id, packet.body, onFresh, null)

    /**
     * WESH Air 1: stores a member's file message. [attach] records the file inside the same
     * transaction and returns false when the file does not match what this phone already holds
     * under the same root, in which case nothing is stored.
     */
    fun receiveFile(peer: String, packet: WeshPacket.GroupFile, onFresh: () -> Unit, attach: (SQLiteDatabase) -> Boolean): Boolean =
        receive(peer, packet.group, packet.id, packet.name, onFresh, attach)

    private fun receive(peer: String, group: String, id: String, body: String, onFresh: () -> Unit,
        attach: ((SQLiteDatabase) -> Boolean)?): Boolean = chats.write { db ->
        val packet = WeshPacket.GroupMessage(group, id, body)
        val bytes = packet.body.encodeToByteArray(throwOnInvalidSequence = true)
        if (packet.body.isBlank() || bytes.size > 4096) return@write false
        if (!idPattern.matches(packet.group) || !idPattern.matches(packet.id)) return@write false
        val self = self(db)
        if (!active(db, packet.group) || !GroupRules.acceptMessage(read(db, packet.group), peer, self)) return@write false
        val existing = db.rawQuery(
            "SELECT sender FROM group_messages WHERE group_id = ? AND id = ?", arrayOf(packet.group, packet.id)
        ).use { if (it.moveToFirst()) it.getString(0) else null }
        if (existing != null) return@write existing == peer
        val inGroup = db.rawQuery("SELECT COUNT(*) FROM group_messages WHERE group_id = ? AND direction = 'incoming'",
            arrayOf(packet.group)).use { it.moveToFirst(); it.getLong(0) }
        val total = db.rawQuery("SELECT COUNT(*) FROM group_messages WHERE direction = 'incoming'", null)
            .use { it.moveToFirst(); it.getLong(0) }
        if (inGroup >= 5000 || total >= 50000) return@write false
        insertMessage(db, packet.group, packet.id, peer, "incoming", bytes, System.currentTimeMillis())
        if (attach != null && !attach(db)) {
            db.delete("group_messages", "group_id = ? AND id = ?", arrayOf(packet.group, packet.id))
            return@write false
        }
        onFresh()
        true
    }

    /** Network Memory: whether this phone serves its copies of [group]'s files to other members. */
    fun setServeCopies(group: String, serve: Boolean) = chats.write { db ->
        check(db.update("chat_groups", ContentValues().apply { put("serve_copies", if (serve) 1 else 0) }, "id = ?", arrayOf(group)) == 1) {
            "El grupo ya no está en este teléfono."
        }
    }

    fun servesCopies(group: String): Boolean =
        chats.storage.readableDatabase.rawQuery("SELECT serve_copies FROM chat_groups WHERE id = ?", arrayOf(group))
            .use { it.moveToFirst() && it.getInt(0) == 1 }

    /**
     * WESH Zones history: queues for [peer], who joined [zone] after them, this phone's own recent text
     * messages there (at most [ZoneHistory.MAX_MESSAGES], the last [ZoneHistory.WINDOW_MS]). Files are
     * left out. Each goes once, as an ordinary group message any WESH version takes. Returns how many.
     */
    fun queueHistory(peer: String, zone: String, now: Long = System.currentTimeMillis()): Int = chats.write { db ->
        if (!active(db, zone)) return@write 0
        val self = self(db)
        val ids = db.rawQuery(
            """SELECT m.id FROM group_messages m
                JOIN zones z ON z.group_id = m.group_id
                JOIN group_members gm ON gm.group_id = m.group_id AND gm.fingerprint = ? AND gm.member = 1
                WHERE m.group_id = ? AND m.direction = 'outgoing' AND m.sender = ? AND m.recorded_at_ms >= ?
                AND NOT EXISTS (SELECT 1 FROM group_outbox o WHERE o.group_id = m.group_id AND o.message_id = m.id AND o.recipient = ?)
                AND NOT EXISTS (SELECT 1 FROM swarm_shares s WHERE s.group_id = m.group_id AND s.message_id = m.id)
                ORDER BY m.recorded_at_ms DESC, m.id LIMIT ${com.wesh.app.nexus.ZoneHistory.MAX_MESSAGES}""",
            arrayOf(peer, zone, self, (now - com.wesh.app.nexus.ZoneHistory.WINDOW_MS).toString(), peer)
        ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        ids.forEach { id ->
            db.insertOrThrow("group_outbox", null, ContentValues().apply {
                put("group_id", zone)
                put("message_id", id)
                put("recipient", peer)
                put("history", 1)
                put("updated_at_ms", now)
            })
        }
        ids.size
    }

    /** When [peer] confirmed a history message: the time it was written here, to tell them. Null for ordinary ones. */
    fun historyTime(peer: String, group: String, id: String): Long? =
        chats.storage.readableDatabase.rawQuery(
            """SELECT m.recorded_at_ms FROM group_outbox o JOIN group_messages m ON m.group_id = o.group_id AND m.id = o.message_id
                WHERE o.group_id = ? AND o.message_id = ? AND o.recipient = ? AND o.history = 1""",
            arrayOf(group, id, peer)
        ).use { if (it.moveToFirst()) it.getLong(0) else null }

    fun acknowledge(peer: String, group: String, id: String): Boolean = chats.write { db ->
        db.update("group_outbox", ContentValues().apply {
            put("state", "delivered")
            put("updated_at_ms", System.currentTimeMillis())
        }, "group_id = ? AND message_id = ? AND recipient = ? AND state = 'pending'", arrayOf(group, id, peer)) == 1
    }

    private fun fileInfo(root: ByteArray, mime: String, size: Long, state: String, have: ByteArray?): SwarmFileInfo {
        val chunks = com.wesh.app.nexus.SwarmLimits.chunks(size)
        val received = if (state == "complete") chunks else have?.let { java.util.BitSet.valueOf(it).get(0, chunks).cardinality() } ?: 0
        return SwarmFileInfo(root.joinToString("") { "%02x".format(it) }, mime, size, state, received, chunks)
    }

    private fun writeMembers(db: SQLiteDatabase, state: GroupState, self: String) {
        db.execSQL("UPDATE group_members SET member = 0 WHERE group_id = ?", arrayOf(state.id))
        state.members.forEach { member ->
            db.insertWithOnConflict("group_members", null, ContentValues().apply {
                put("group_id", state.id)
                put("fingerprint", member)
            }, SQLiteDatabase.CONFLICT_IGNORE)
            db.execSQL("UPDATE group_members SET member = 1 WHERE group_id = ? AND fingerprint = ?", arrayOf(state.id, member))
        }
        db.execSQL(
            "UPDATE group_members SET acked_version = ? WHERE group_id = ? AND fingerprint = ?",
            arrayOf<Any>(state.version, state.id, self)
        )
    }

    private fun read(db: SQLiteDatabase, group: String): GroupState? {
        data class Row(val version: Long, val name: ByteArray, val admin: String, val channel: Boolean)
        val row = db.rawQuery("SELECT version, name, admin, kind FROM chat_groups WHERE id = ?", arrayOf(group)).use {
            if (it.moveToFirst()) Row(it.getLong(0), it.getBlob(1), it.getString(2), it.getString(3) == "channel") else null
        } ?: return null
        val members = db.rawQuery("SELECT fingerprint FROM group_members WHERE group_id = ? AND member = 1", arrayOf(group))
            .use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }
        val name = ChatCipher.decrypt(row.name, group, group, "group-name").decodeToString()
        val zone = db.rawQuery("SELECT 1 FROM zones WHERE group_id = ?", arrayOf(group)).use { it.moveToFirst() }
        return GroupState(group, row.version, name, row.admin, members, row.channel, zone)
    }

    private fun active(db: SQLiteDatabase, group: String): Boolean =
        db.rawQuery("SELECT active FROM chat_groups WHERE id = ?", arrayOf(group)).use { it.moveToFirst() && it.getInt(0) == 1 }

    private fun sealName(db: SQLiteDatabase, state: GroupState): ByteArray =
        ChatCipher.encrypt(db, state.name.encodeToByteArray(), state.id, state.id, "group-name")

    private fun insertMessage(db: SQLiteDatabase, group: String, id: String, sender: String, direction: String, bytes: ByteArray, time: Long) {
        db.insertOrThrow("group_messages", null, ContentValues().apply {
            put("group_id", group)
            put("id", id)
            put("sender", sender)
            put("direction", direction)
            put("body", ChatCipher.encrypt(db, bytes, group, id, "group-$direction"))
            put("recorded_at_ms", time)
        })
    }

    private fun self(db: SQLiteDatabase): String =
        db.rawQuery("SELECT fingerprint FROM local_identity WHERE singleton = 1", null).use {
            check(it.moveToFirst()) { "Abre tu perfil antes de usar grupos." }
            it.getString(0)
        }

    private fun contact(db: SQLiteDatabase, fingerprint: String): Boolean =
        db.rawQuery(
            "SELECT 1 FROM contacts WHERE fingerprint = ? AND verified_at_ms IS NOT NULL AND blocked_at_ms IS NULL",
            arrayOf(fingerprint)
        ).use { it.moveToFirst() }
}
