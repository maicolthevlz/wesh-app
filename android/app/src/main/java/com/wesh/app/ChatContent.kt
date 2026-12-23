package com.wesh.app

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.wesh.app.nexus.ContentKind
import com.wesh.app.nexus.ContentRules
import com.wesh.app.nexus.ContentTarget
import java.util.UUID

/**
 * WESH Content 1 on this phone: reactions, edits, delete requests and local deletion, with the
 * actions waiting in `content_outbox` until the other phone says whether it applied them.
 * Reactions and new texts are sealed with the Keystore key like message bodies.
 */
internal class ChatContent(private val store: ChatStore, private val media: ChatMedia) {
    /** Where a delete request stands for the person who sent it. */
    enum class DeleteState { PENDING, APPLIED, REFUSED }

    private data class Target(val outgoing: Boolean, val time: Long, val deleted: Boolean, val hidden: Boolean, val hasFile: Boolean)

    fun react(peer: String, messageId: String, emoji: String) {
        require(ContentRules.validReaction(emoji))
        store.write { db ->
            val chat = store.conversation(db, peer)
            val target = target(db, chat, messageId)
            check(target != null && !target.deleted && !target.hidden) { "El mensaje ya no está." }
            setReaction(db, chat, messageId, "me", emoji)
            db.delete("content_outbox", "conversation_id = ? AND target = ? AND kind = ? AND state = 'pending'",
                arrayOf(chat, messageId, ContentKind.REACTION.code.toString()))
            enqueue(db, chat, ContentKind.REACTION, messageId, emoji)
        }
    }

    fun edit(peer: String, messageId: String, text: String) {
        require(ContentRules.validText(text))
        val bytes = store.messageBytes(text)
        store.write { db ->
            val chat = store.conversation(db, peer)
            val target = target(db, chat, messageId)
            check(target != null && !target.hidden &&
                ContentRules.canEdit(target.outgoing, target.time, System.currentTimeMillis(), target.deleted, target.hasFile)) {
                "Solo se pueden editar tus mensajes de texto durante 15 minutos."
            }
            db.update("messages", ContentValues().apply {
                put("body", ChatCipher.encrypt(db, bytes, chat, messageId, "outgoing"))
                put("edited_at_ms", System.currentTimeMillis())
            }, "conversation_id = ? AND id = ?", arrayOf(chat, messageId))
            db.delete("content_outbox", "conversation_id = ? AND target = ? AND kind = ? AND state = 'pending'",
                arrayOf(chat, messageId, ContentKind.EDIT.code.toString()))
            enqueue(db, chat, ContentKind.EDIT, messageId, text)
        }
    }

    /** Deletes the person's own message here and asks the other phone to delete it too. */
    fun requestDelete(peer: String, messageId: String) {
        store.write { db ->
            val chat = store.conversation(db, peer)
            val target = target(db, chat, messageId)
            check(target != null && !target.hidden && ContentRules.canRequestDelete(target.outgoing, target.deleted)) {
                "Solo se puede pedir borrar tus propios mensajes."
            }
            erase(db, chat, messageId, "outgoing", "deleted_at_ms")
            enqueue(db, chat, ContentKind.DELETE, messageId, "")
        }
    }

    /** Removes a message from this phone only. The other phone is not told. */
    fun hide(peer: String, messageId: String) {
        store.write { db ->
            val chat = store.conversation(db, peer, allowBlocked = true)
            val target = target(db, chat, messageId) ?: return@write
            if (target.hidden) return@write
            erase(db, chat, messageId, if (target.outgoing) "outgoing" else "incoming", "hidden_at_ms")
        }
    }

    /** Sets the chat's timer for temporary messages here and tells the other phone. */
    fun setTimer(peer: String, seconds: Long) {
        require(seconds in ContentRules.TIMERS)
        store.write { db ->
            val chat = store.conversation(db, peer)
            storeTimer(db, chat, seconds)
            db.delete("content_outbox", "conversation_id = ? AND kind = ? AND state = 'pending'",
                arrayOf(chat, ContentKind.TIMER.code.toString()))
            enqueue(db, chat, ContentKind.TIMER, UUID.randomUUID().toString(), seconds.toString())
        }
    }

    fun timer(peer: String): Long = store.storage.readableDatabase.rawQuery(
        "SELECT timer_s FROM chat_preferences WHERE conversation_id = ?", arrayOf(peer)
    ).use { if (it.moveToFirst()) it.getLong(0) else 0L }

    /** Erases messages whose time ran out, on this phone. Returns the chats that changed. */
    fun expire(now: Long = System.currentTimeMillis()): Set<String> = store.write { db ->
        val due = db.rawQuery(
            """SELECT conversation_id, id, direction FROM messages
                WHERE expires_at_ms IS NOT NULL AND expires_at_ms <= ? AND hidden_at_ms IS NULL LIMIT 500""",
            arrayOf(now.toString())
        ).use { c -> buildList { while (c.moveToNext()) add(Triple(c.getString(0), c.getString(1), c.getString(2))) } }
        due.forEach { (chat, id, direction) -> erase(db, chat, id, direction, "hidden_at_ms") }
        due.map { it.first }.toSet()
    }

    /** Actions still waiting for the other phone, oldest first. */
    fun pending(peer: String): List<WeshPacket.ContentAction> = store.write { db ->
        val chat = store.conversation(db, peer)
        db.rawQuery(
            """SELECT id, kind, target, body FROM content_outbox
                WHERE conversation_id = ? AND state = 'pending' ORDER BY created_at_ms, id LIMIT 64""", arrayOf(chat)
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val text = if (c.isNull(3)) "" else ChatCipher.decrypt(c.getBlob(3), chat, id, "content").decodeToString()
                    add(WeshPacket.ContentAction(id, ContentRules.VERSION, c.getInt(1), c.getString(2), text))
                }
            }
        }
    }

    /** The other phone's answer. Reactions and edits are forgotten once answered; delete requests stay for the chat. */
    fun acknowledge(peer: String, id: String, applied: Boolean) {
        store.write { db ->
            val chat = store.conversation(db, peer, allowBlocked = true)
            db.update("content_outbox", ContentValues().apply { put("state", if (applied) "applied" else "refused") },
                "conversation_id = ? AND id = ? AND state = 'pending'", arrayOf(chat, id))
            db.delete("content_outbox", "conversation_id = ? AND id = ? AND kind != ? AND state != 'pending'",
                arrayOf(chat, id, ContentKind.DELETE.code.toString()))
        }
    }

    /** Applies an action from [peer] if the rules allow it. Returns whether it was applied here. */
    fun apply(peer: String, action: WeshPacket.ContentAction): Boolean = store.write { db ->
        val chat = store.conversation(db, peer)
        if (action.version == ContentRules.VERSION && action.kind == ContentKind.TIMER.code) {
            if (!ContentRules.validTimer(action.text)) return@write false
            storeTimer(db, chat, action.text.toLong())
            return@write true
        }
        if (action.version == ContentRules.VERSION && action.kind == ContentKind.ZONE_TIME.code)
            return@write placeZoneMessage(db, peer, action.target, action.text)
        val row = target(db, chat, action.target)
        // A message this person removed locally is already gone, so the author's delete request holds.
        if (row != null && row.hidden && !row.outgoing && action.version == ContentRules.VERSION &&
            action.kind == ContentKind.DELETE.code && action.text.isEmpty()) return@write true
        val target = row?.let { ContentTarget(fromPeer = !it.outgoing, deleted = it.deleted || it.hidden, hasFile = it.hasFile) }
        if (ContentRules.accept(action.version, action.kind, action.text, target) != ContentRules.Decision.APPLY) return@write false
        when (ContentKind.of(action.kind)) {
            ContentKind.REACTION -> setReaction(db, chat, action.target, "peer", action.text)
            ContentKind.EDIT -> db.update("messages", ContentValues().apply {
                put("body", ChatCipher.encrypt(db, store.messageBytes(action.text), chat, action.target, "incoming"))
                put("edited_at_ms", System.currentTimeMillis())
            }, "conversation_id = ? AND id = ?", arrayOf(chat, action.target))
            ContentKind.DELETE -> erase(db, chat, action.target, "incoming", "deleted_at_ms")
            ContentKind.PLAYED -> if (!media.playedThere(db, chat, action.target)) return@write false
            ContentKind.TIMER, ContentKind.ZONE_TIME, null -> return@write false
        }
        true
    }

    /** Moves a zone message [peer] wrote, and handed over late, to the time they wrote it. */
    private fun placeZoneMessage(db: SQLiteDatabase, peer: String, id: String, text: String): Boolean {
        val (group, claimed) = com.wesh.app.nexus.ZoneHistory.decode(text) ?: return false
        val arrived = db.rawQuery(
            """SELECT m.recorded_at_ms FROM group_messages m JOIN zones z ON z.group_id = m.group_id
                WHERE m.group_id = ? AND m.id = ? AND m.sender = ? AND m.direction = 'incoming'""",
            arrayOf(group, id, peer)
        ).use { if (it.moveToFirst()) it.getLong(0) else null } ?: return false
        val time = com.wesh.app.nexus.ZoneHistory.placedAt(claimed, arrived) ?: return true
        db.update("group_messages", ContentValues().apply { put("recorded_at_ms", time) },
            "group_id = ? AND id = ?", arrayOf(group, id))
        return true
    }

    /** Reactions in a chat: message id to (author to emoji), author being "me" or "peer". */
    fun reactions(peer: String): Map<String, Map<String, String>> {
        val db = store.storage.readableDatabase
        val chat = store.conversation(db, peer, allowBlocked = true)
        return db.rawQuery(
            "SELECT message_id, author, emoji FROM message_reactions WHERE conversation_id = ?", arrayOf(chat)
        ).use { c ->
            buildMap<String, MutableMap<String, String>> {
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val author = c.getString(1)
                    getOrPut(id) { mutableMapOf() }[author] =
                        ChatCipher.decrypt(c.getBlob(2), chat, id, "reaction-$author").decodeToString()
                }
            }
        }
    }

    fun deleteStates(peer: String): Map<String, DeleteState> {
        val db = store.storage.readableDatabase
        val chat = store.conversation(db, peer, allowBlocked = true)
        return db.rawQuery(
            "SELECT target, state FROM content_outbox WHERE conversation_id = ? AND kind = ?",
            arrayOf(chat, ContentKind.DELETE.code.toString())
        ).use { c ->
            buildMap {
                while (c.moveToNext()) put(c.getString(0), when (c.getString(1)) {
                    "applied" -> DeleteState.APPLIED
                    "refused" -> DeleteState.REFUSED
                    else -> DeleteState.PENDING
                })
            }
        }
    }

    private fun target(db: SQLiteDatabase, chat: String, messageId: String): Target? = db.rawQuery(
        """SELECT m.direction, m.recorded_at_ms, m.deleted_at_ms IS NOT NULL, m.hidden_at_ms IS NOT NULL, md.message_id IS NOT NULL
            FROM messages m LEFT JOIN media md ON md.conversation_id = m.conversation_id AND md.message_id = m.id
            WHERE m.conversation_id = ? AND m.id = ?""", arrayOf(chat, messageId)
    ).use { c ->
        if (!c.moveToFirst()) null
        else Target(c.getString(0) == "outgoing", c.getLong(1), c.getInt(2) == 1, c.getInt(3) == 1, c.getInt(4) == 1)
    }

    private fun storeTimer(db: SQLiteDatabase, chat: String, seconds: Long) {
        db.insertWithOnConflict("chat_preferences", null, ContentValues().apply { put("conversation_id", chat) },
            SQLiteDatabase.CONFLICT_IGNORE)
        db.update("chat_preferences", ContentValues().apply { put("timer_s", seconds) }, "conversation_id = ?", arrayOf(chat))
    }

    private fun setReaction(db: SQLiteDatabase, chat: String, messageId: String, author: String, emoji: String) {
        if (emoji.isEmpty()) {
            db.delete("message_reactions", "conversation_id = ? AND message_id = ? AND author = ?", arrayOf(chat, messageId, author))
            return
        }
        db.insertWithOnConflict("message_reactions", null, ContentValues().apply {
            put("conversation_id", chat)
            put("message_id", messageId)
            put("author", author)
            put("emoji", ChatCipher.encrypt(db, emoji.encodeToByteArray(), chat, messageId, "reaction-$author"))
            put("recorded_at_ms", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /**
     * Replaces the body with a sealed placeholder and drops reactions, pending sends, pending actions
     * about it and any file. The row stays so a late copy cannot bring the message back.
     */
    private fun erase(db: SQLiteDatabase, chat: String, messageId: String, direction: String, column: String) {
        db.update("messages", ContentValues().apply {
            put("body", ChatCipher.encrypt(db, PLACEHOLDER, chat, messageId, direction))
            put(column, System.currentTimeMillis())
            putNull("pinned_at_ms")
            putNull("starred_at_ms")
        }, "conversation_id = ? AND id = ?", arrayOf(chat, messageId))
        db.delete("message_reactions", "conversation_id = ? AND message_id = ?", arrayOf(chat, messageId))
        db.delete("outbox", "conversation_id = ? AND message_id = ?", arrayOf(chat, messageId))
        db.delete("content_outbox", "conversation_id = ? AND target = ? AND state = 'pending'", arrayOf(chat, messageId))
        media.erase(db, chat, messageId)
    }

    /** WESH Zones history: tells [peer] when this phone wrote the zone message it just handed them. */
    fun zoneTime(peer: String, group: String, messageId: String, time: Long) {
        store.write { db -> enqueue(db, store.conversation(db, peer, allowBlocked = true), ContentKind.ZONE_TIME, messageId,
            com.wesh.app.nexus.ZoneHistory.encode(group, time)) }
    }

    /** Tells [peer] that their once-only note or photo was heard or seen here. */
    fun played(peer: String, messageId: String) {
        store.write { db -> enqueue(db, store.conversation(db, peer, allowBlocked = true), ContentKind.PLAYED, messageId, "") }
    }

    private fun enqueue(db: SQLiteDatabase, chat: String, kind: ContentKind, target: String, text: String) {
        val id = UUID.randomUUID().toString()
        db.insertOrThrow("content_outbox", null, ContentValues().apply {
            put("conversation_id", chat)
            put("id", id)
            put("kind", kind.code)
            put("target", target)
            if (text.isEmpty()) putNull("body")
            else put("body", ChatCipher.encrypt(db, text.encodeToByteArray(), chat, id, "content"))
            put("created_at_ms", System.currentTimeMillis())
        })
    }

    private companion object {
        val PLACEHOLDER = byteArrayOf(0x2d)
    }
}
