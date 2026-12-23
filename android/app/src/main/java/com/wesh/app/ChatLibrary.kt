package com.wesh.app

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase

/**
 * Chats 2.0 local organisation (WESH NEXT Block C): pinned and starred messages, archived and muted
 * chats, and search. All of it stays on this phone; the other person is never told.
 */
internal class ChatLibrary(private val store: ChatStore) {
    data class ChatPreferences(val archived: Boolean, val mutedUntil: Long?)
    data class Found(val peer: String, val alias: String, val id: String, val body: String, val outgoing: Boolean, val time: Long)

    fun preferences(): Map<String, ChatPreferences> = store.storage.readableDatabase.rawQuery(
        "SELECT conversation_id, archived_at_ms, muted_until_ms FROM chat_preferences", null
    ).use { c ->
        buildMap { while (c.moveToNext()) put(c.getString(0), ChatPreferences(!c.isNull(1), if (c.isNull(2)) null else c.getLong(2))) }
    }

    /** Whether new messages from [peer] should stay silent right now. */
    fun muted(peer: String, now: Long = System.currentTimeMillis()): Boolean =
        preferences()[peer]?.mutedUntil?.let { it == 0L || it > now } == true

    fun setArchived(peer: String, archived: Boolean) = setPreference(peer, "archived_at_ms", if (archived) System.currentTimeMillis() else null)

    /** [until] 0 mutes until undone, a time mutes until then, null unmutes. */
    fun setMuted(peer: String, until: Long?) {
        require(until == null || until == 0L || until > System.currentTimeMillis())
        setPreference(peer, "muted_until_ms", until)
    }

    /** Pins or stars a message. At most [MAX_PINNED] pinned messages per chat. */
    fun setFlag(peer: String, messageId: String, flag: String, on: Boolean) {
        val column = when (flag) { "pinned" -> "pinned_at_ms"; "starred" -> "starred_at_ms"; else -> throw IllegalArgumentException(flag) }
        store.write { db ->
            val chat = store.conversation(db, peer, allowBlocked = true)
            if (on && column == "pinned_at_ms") {
                val pinned = db.rawQuery("SELECT COUNT(*) FROM messages WHERE conversation_id = ? AND pinned_at_ms IS NOT NULL AND id != ?",
                    arrayOf(chat, messageId)).use { it.moveToFirst(); it.getInt(0) }
                check(pinned < MAX_PINNED) { "Puedes fijar hasta $MAX_PINNED mensajes por chat." }
            }
            val changed = db.update("messages", ContentValues().apply {
                if (on) put(column, System.currentTimeMillis()) else putNull(column)
            }, "conversation_id = ? AND id = ? AND deleted_at_ms IS NULL AND hidden_at_ms IS NULL", arrayOf(chat, messageId))
            check(changed == 1) { "El mensaje ya no está." }
        }
    }

    /** Message ids with their pinned and starred times, for one chat. */
    fun flags(peer: String): Map<String, Pair<Long?, Long?>> {
        val db = store.storage.readableDatabase
        val chat = store.conversation(db, peer, allowBlocked = true)
        return db.rawQuery(
            """SELECT id, pinned_at_ms, starred_at_ms FROM messages WHERE conversation_id = ?
                AND (pinned_at_ms IS NOT NULL OR starred_at_ms IS NOT NULL)""", arrayOf(chat)
        ).use { c ->
            buildMap { while (c.moveToNext()) put(c.getString(0), (if (c.isNull(1)) null else c.getLong(1)) to (if (c.isNull(2)) null else c.getLong(2))) }
        }
    }

    /**
     * Searches the text of messages on this phone, newest first. Bodies are sealed, so each one is
     * opened here to compare; the search never leaves the phone. [only] "starred" or "pinned" lists
     * those messages instead of matching text.
     */
    fun search(query: String, peer: String?, only: String? = null, limit: Int = 50): List<Found> {
        val needle = if (only == null) query.trim().lowercase() else ""
        require(only in setOf(null, "starred", "pinned"))
        require(only != null || needle.length in 2..100)
        val db = store.storage.readableDatabase
        val args = mutableListOf<String>()
        val where = StringBuilder("m.deleted_at_ms IS NULL AND m.hidden_at_ms IS NULL AND p.verified_at_ms IS NOT NULL")
        if (peer != null) { where.append(" AND c.peer_fingerprint = ?"); args += peer }
        if (only == "starred") where.append(" AND m.starred_at_ms IS NOT NULL")
        if (only == "pinned") where.append(" AND m.pinned_at_ms IS NOT NULL")
        return db.rawQuery(
            """SELECT c.peer_fingerprint, p.display_name, m.conversation_id, m.id, m.direction, m.body, m.recorded_at_ms
                FROM messages m JOIN conversations c ON c.id = m.conversation_id
                JOIN contacts p ON p.fingerprint = c.peer_fingerprint
                LEFT JOIN media md ON md.conversation_id = m.conversation_id AND md.message_id = m.id
                WHERE $where AND (md.message_id IS NULL OR ? = 'list')
                ORDER BY m.recorded_at_ms DESC, m.id DESC LIMIT $SCAN""", (args + if (only == null) "text" else "list").toTypedArray()
        ).use { c ->
            buildList {
                while (c.moveToNext() && size < limit) {
                    val id = c.getString(3)
                    val direction = c.getString(4)
                    val body = runCatching { ChatCipher.decrypt(c.getBlob(5), c.getString(2), id, direction).decodeToString() }.getOrNull() ?: continue
                    if (WeshZoneShare.decode(body) != null) continue
                    if (needle.isNotEmpty() && !body.lowercase().contains(needle)) continue
                    add(Found(c.getString(0), c.getString(1), id, body, direction == "outgoing", c.getLong(6)))
                }
            }
        }
    }

    /** Keeps unsent text for a chat on this phone, sealed like messages. Blank text removes it. */
    fun setDraft(peer: String, text: String) {
        val bytes = text.encodeToByteArray()
        require(bytes.size <= 4096)
        store.write { db ->
            val chat = store.conversation(db, peer, allowBlocked = true)
            db.insertWithOnConflict("chat_preferences", null, ContentValues().apply { put("conversation_id", chat) },
                SQLiteDatabase.CONFLICT_IGNORE)
            db.update("chat_preferences", ContentValues().apply {
                if (text.isBlank()) putNull("draft") else put("draft", ChatCipher.encrypt(db, bytes, chat, DRAFT, DRAFT))
            }, "conversation_id = ?", arrayOf(chat))
        }
    }

    /** Unsent text per chat. A draft that cannot be opened is left out. */
    fun drafts(): Map<String, String> = store.storage.readableDatabase.rawQuery(
        "SELECT conversation_id, draft FROM chat_preferences WHERE draft IS NOT NULL", null
    ).use { c ->
        buildMap {
            while (c.moveToNext()) runCatching { ChatCipher.decrypt(c.getBlob(1), c.getString(0), DRAFT, DRAFT).decodeToString() }
                .getOrNull()?.let { put(c.getString(0), it) }
        }
    }

    private fun setPreference(peer: String, column: String, value: Long?) {
        store.write { db ->
            val chat = store.conversation(db, peer, allowBlocked = true)
            db.insertWithOnConflict("chat_preferences", null, ContentValues().apply { put("conversation_id", chat) },
                SQLiteDatabase.CONFLICT_IGNORE)
            db.update("chat_preferences", ContentValues().apply { if (value == null) putNull(column) else put(column, value) },
                "conversation_id = ?", arrayOf(chat))
        }
    }

    companion object {
        private const val DRAFT = "draft"
        const val MAX_PINNED = 3
        /** How many recent messages a search opens at most. */
        private const val SCAN = 20_000
    }
}
