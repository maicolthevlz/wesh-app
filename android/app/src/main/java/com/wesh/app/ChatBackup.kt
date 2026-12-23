package com.wesh.app

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase

/**
 * WESH Everywhere backups: what is read from this phone and how a backup is put back.
 *
 * Notes travel with the backup. Left out on purpose: temporary messages (the person chose for them to disappear), deleted or
 * hidden ones, files and voice notes (too big for one file, see EVERYWHERE.md), groups and zones,
 * and every private key, which Android Keystore never lets out.
 */
internal class ChatBackup(private val store: ChatStore) {
    data class Restored(val contacts: Int, val messages: Int, val skipped: Int, val notes: Int = 0)

    fun collect(): BackupContent {
        val db = store.storage.readableDatabase
        val alias = db.rawQuery("SELECT display_name FROM local_identity", null).use { if (it.moveToFirst()) it.getString(0) else null }
        val contacts = db.rawQuery(
            "SELECT fingerprint, public_key, display_name, blocked_at_ms FROM contacts ORDER BY fingerprint", null
        ).use { row ->
            buildList { while (row.moveToNext()) add(BackupContact(row.getString(0), row.getBlob(1), row.getString(2), !row.isNull(3))) }
        }
        var size = 0L
        val messages = db.rawQuery(
            """SELECT c.peer_fingerprint, m.conversation_id, m.id, m.direction, m.body, m.recorded_at_ms, m.reply_to,
                    EXISTS (SELECT 1 FROM receipts r WHERE r.conversation_id = m.conversation_id AND r.message_id = m.id AND r.kind = 'delivered')
                FROM messages m JOIN conversations c ON c.id = m.conversation_id
                WHERE m.body_format = 1 AND m.deleted_at_ms IS NULL AND m.hidden_at_ms IS NULL AND m.expires_at_ms IS NULL
                    AND NOT EXISTS (SELECT 1 FROM media md WHERE md.conversation_id = m.conversation_id AND md.message_id = m.id)
                ORDER BY m.recorded_at_ms, m.id""", null
        ).use { row ->
            buildList {
                while (row.moveToNext()) {
                    check(this.size < BackupPayload.MAX_MESSAGES) { "Tienes demasiados mensajes para una sola copia." }
                    val body = ChatCipher.decrypt(row.getBlob(4), row.getString(1), row.getString(2), row.getString(3)).decodeToString()
                    size += body.length * 4L + 256
                    check(size <= 20L * 1024 * 1024) { "Tus chats pasan de 20 MB de texto y no caben en una sola copia." }
                    add(BackupMessage(row.getString(0), row.getString(2), row.getString(3) == "outgoing", body,
                        row.getLong(5), row.getString(6), row.getInt(7) == 1))
                }
            }
        }
        val notes = ChatEverywhere(store).notes().map { BackupNote(it.id, it.text, it.changedAtMs) }
        return BackupContent(System.currentTimeMillis(), alias, contacts, messages, notes)
    }

    /**
     * Adds what this phone doesn't have yet and changes nothing it already has. A contact that is new
     * here comes back unverified, so no message can go to it until both phones verify each other
     * again; nothing is queued for sending, and only receipts the old phone really got come back.
     */
    fun restore(content: BackupContent): Restored = store.write { db ->
        val self = db.rawQuery("SELECT fingerprint FROM local_identity", null).use { if (it.moveToFirst()) it.getString(0) else null }
        var contacts = 0; var messages = 0; var skipped = 0
        val chats = HashMap<String, String>()
        for (person in content.contacts) {
            if (person.fingerprint == self) { skipped++; continue }
            val existing = db.rawQuery("SELECT public_key FROM contacts WHERE fingerprint = ?", arrayOf(person.fingerprint))
                .use { if (it.moveToFirst()) it.getBlob(0) else null }
            if (existing != null && !existing.contentEquals(person.publicKey)) { skipped++; continue }
            if (existing == null) {
                db.insertOrThrow("contacts", null, ContentValues().apply {
                    put("fingerprint", person.fingerprint)
                    put("public_key", person.publicKey)
                    put("display_name", person.alias)
                    if (person.blocked) put("blocked_at_ms", System.currentTimeMillis())
                })
                contacts++
            }
            db.insertWithOnConflict("conversations", null, ContentValues().apply {
                put("id", person.fingerprint)
                put("peer_fingerprint", person.fingerprint)
                put("created_at_ms", System.currentTimeMillis())
            }, SQLiteDatabase.CONFLICT_IGNORE)
            db.rawQuery("SELECT id FROM conversations WHERE peer_fingerprint = ?", arrayOf(person.fingerprint))
                .use { if (it.moveToFirst()) chats[person.fingerprint] = it.getString(0) }
        }
        for (message in content.messages) {
            val chat = chats[message.peer]
            if (chat == null) { skipped++; continue }
            val present = db.rawQuery("SELECT 1 FROM messages WHERE conversation_id = ? AND id = ?", arrayOf(chat, message.id))
                .use { it.moveToFirst() }
            if (present) continue
            val direction = if (message.outgoing) "outgoing" else "incoming"
            db.insertOrThrow("messages", null, ContentValues().apply {
                put("conversation_id", chat)
                put("id", message.id)
                put("direction", direction)
                put("body", ChatCipher.encrypt(db, store.messageBytes(message.body), chat, message.id, direction))
                put("body_format", 1)
                put("recorded_at_ms", message.time)
                message.replyTo?.let { put("reply_to", it) }
            })
            if (message.outgoing && message.delivered) {
                db.insertWithOnConflict("receipts", null, ContentValues().apply {
                    put("conversation_id", chat)
                    put("message_id", message.id)
                    put("kind", "delivered")
                    put("recorded_at_ms", message.time)
                }, SQLiteDatabase.CONFLICT_IGNORE)
            }
            messages++
        }
        var notes = 0
        for (note in content.notes) {
            val present = db.rawQuery("SELECT 1 FROM own_notes WHERE id = ?", arrayOf(note.id)).use { it.moveToFirst() }
            if (present) continue
            db.insertOrThrow("own_notes", null, ContentValues().apply {
                put("id", note.id)
                put("body", ChatCipher.encrypt(db, note.text.encodeToByteArray(), ChatEverywhere.CHAT, note.id, ChatEverywhere.PURPOSE))
                put("changed_at_ms", note.changedAtMs)
                put("origin", self ?: "0".repeat(64))
                put("removed", 0)
            })
            notes++
        }
        Restored(contacts, messages, skipped, notes)
    }
}
