package com.wesh.app

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.wesh.app.nexus.EverywhereMessage
import com.wesh.app.nexus.EverywhereSync
import com.wesh.app.nexus.NoteVersion
import java.util.UUID

/**
 * WESH Everywhere between the same person's devices: which verified contacts are their own other
 * devices, the notes kept in step with them, and text from the clipboard sent on an explicit tap.
 *
 * Marking a device is local and one-sided: this phone sends notes only to devices its owner marked,
 * and accepts notes only from them. Both devices have to mark each other for notes to go both ways.
 */
internal class ChatEverywhere(private val store: ChatStore) {
    data class Device(val fingerprint: String, val alias: String, val own: Boolean, val blocked: Boolean)
    data class Note(val id: String, val text: String, val changedAtMs: Long)

    class Refused(message: String) : Exception(message)

    /** Every verified contact, with whether it is marked as one of this person's devices. */
    fun devices(): List<Device> = store.storage.readableDatabase.rawQuery(
        """SELECT fingerprint, display_name, own_device_at_ms IS NOT NULL, blocked_at_ms IS NOT NULL FROM contacts
            WHERE verified_at_ms IS NOT NULL ORDER BY own_device_at_ms IS NULL, display_name, fingerprint""", null
    ).use { row -> buildList { while (row.moveToNext()) add(Device(row.getString(0), row.getString(1), row.getInt(2) == 1, row.getInt(3) == 1)) } }

    private fun ownDevices(db: SQLiteDatabase): List<String> = db.rawQuery(
        """SELECT fingerprint FROM contacts WHERE own_device_at_ms IS NOT NULL
            AND verified_at_ms IS NOT NULL AND blocked_at_ms IS NULL""", null
    ).use { row -> buildList { while (row.moveToNext()) add(row.getString(0)) } }

    fun isOwnDevice(fingerprint: String): Boolean = store.storage.readableDatabase.rawQuery(
        """SELECT 1 FROM contacts WHERE fingerprint = ? AND own_device_at_ms IS NOT NULL
            AND verified_at_ms IS NOT NULL AND blocked_at_ms IS NULL""", arrayOf(fingerprint)
    ).use { it.moveToFirst() }

    /**
     * Marks or unmarks a verified contact as one of this person's devices. Marking sends every note
     * to it once, so a new device starts with the same notes. Returns how many notes were sent.
     */
    fun setOwn(fingerprint: String, own: Boolean): Int {
        val changed = store.write { db ->
            val row = db.rawQuery("SELECT verified_at_ms IS NOT NULL, blocked_at_ms IS NOT NULL FROM contacts WHERE fingerprint = ?",
                arrayOf(fingerprint)).use { if (it.moveToFirst()) (it.getInt(0) == 1) to (it.getInt(1) == 1) else null }
                ?: throw Refused("Ese contacto no existe.")
            if (!row.first) throw Refused("Primero verifica ese dispositivo en persona.")
            if (own && row.second) throw Refused("Ese contacto está bloqueado.")
            db.update("contacts", ContentValues().apply {
                if (own) put("own_device_at_ms", System.currentTimeMillis()) else putNull("own_device_at_ms")
            }, "fingerprint = ?", arrayOf(fingerprint))
        }
        if (!own || changed == 0) return 0
        val all = allVersions()
        all.forEach { store.queue(fingerprint, EverywhereSync.encode(it)) }
        return all.size
    }

    fun notes(): List<Note> = store.storage.readableDatabase.rawQuery(
        "SELECT id, body, changed_at_ms FROM own_notes WHERE removed = 0 ORDER BY changed_at_ms DESC, id", null
    ).use { row ->
        buildList {
            while (row.moveToNext()) {
                val id = row.getString(0)
                add(Note(id, ChatCipher.decrypt(row.getBlob(1), CHAT, id, PURPOSE).decodeToString(), row.getLong(2)))
            }
        }
    }

    private fun allVersions(): List<EverywhereMessage> = store.storage.readableDatabase.rawQuery(
        "SELECT id, body, changed_at_ms, removed FROM own_notes ORDER BY changed_at_ms DESC LIMIT ${EverywhereSync.MAX_NOTES}", null
    ).use { row ->
        buildList {
            while (row.moveToNext()) {
                val id = row.getString(0)
                add(if (row.getInt(3) == 1) EverywhereMessage.NoteRemoved(id, row.getLong(2))
                    else EverywhereMessage.Note(id, row.getLong(2), ChatCipher.decrypt(row.getBlob(1), CHAT, id, PURPOSE).decodeToString()))
            }
        }
    }

    /** Saves a note here and sends it to every device marked as this person's. */
    fun save(id: String?, text: String): Note {
        val clean = text.trimEnd()
        if (!EverywhereSync.noteFits(clean)) throw Refused("La nota está vacía o pasa de 3800 bytes.")
        val noteId = id ?: UUID.randomUUID().toString()
        if (!EverywhereSync.validId(noteId)) throw Refused("Nota no válida.")
        val (devices, time) = store.write { db ->
            val self = self(db)
            val previous = version(db, noteId)
            if (id == null) {
                val count = db.rawQuery("SELECT COUNT(*) FROM own_notes WHERE removed = 0", null).use { it.moveToFirst(); it.getInt(0) }
                if (count >= EverywhereSync.MAX_NOTES) throw Refused("Ya tienes 1000 notas. Borra alguna para crear otra.")
            } else if (previous == null || previous.removed) throw Refused("Esa nota ya no existe.")
            val time = maxOf(System.currentTimeMillis(), (previous?.changedAtMs ?: -1) + 1)
            write(db, noteId, clean, time, self)
            ownDevices(db) to time
        }
        val message = EverywhereSync.encode(EverywhereMessage.Note(noteId, time, clean))
        devices.forEach { runCatching { store.queue(it, message) } }
        return Note(noteId, clean, time)
    }

    fun remove(id: String) {
        if (!EverywhereSync.validId(id)) throw Refused("Nota no válida.")
        val (devices, time) = store.write { db ->
            val previous = version(db, id)?.takeUnless { it.removed } ?: throw Refused("Esa nota ya no existe.")
            val time = maxOf(System.currentTimeMillis(), previous.changedAtMs + 1)
            write(db, id, null, time, self(db))
            ownDevices(db) to time
        }
        val message = EverywhereSync.encode(EverywhereMessage.NoteRemoved(id, time))
        devices.forEach { runCatching { store.queue(it, message) } }
    }

    fun sendClipboard(fingerprint: String, text: String) {
        if (!isOwnDevice(fingerprint)) throw Refused("Solo puedes enviar el portapapeles a tus propios dispositivos.")
        if (!EverywhereSync.clipboardFits(text)) throw Refused("El portapapeles está vacío o pasa de 3900 bytes.")
        store.queue(fingerprint, EverywhereSync.encode(EverywhereMessage.Clipboard(text)))
    }

    /** Applies a note from one of this person's devices. Anything else is left as a plain message. */
    fun apply(peer: String, message: EverywhereMessage): Boolean {
        if (message is EverywhereMessage.Clipboard || !isOwnDevice(peer)) return false
        return store.write { db ->
            val (id, time, text) = when (message) {
                is EverywhereMessage.Note -> Triple(message.id, message.changedAtMs, message.text)
                is EverywhereMessage.NoteRemoved -> Triple(message.id, message.changedAtMs, null)
                is EverywhereMessage.Clipboard -> return@write false
            }
            val incoming = NoteVersion(time, peer, text == null)
            if (!EverywhereSync.wins(incoming, version(db, id), System.currentTimeMillis())) return@write false
            if (text != null && version(db, id) == null) {
                val count = db.rawQuery("SELECT COUNT(*) FROM own_notes", null).use { it.moveToFirst(); it.getInt(0) }
                if (count >= EverywhereSync.MAX_NOTES * 2) return@write false
            }
            write(db, id, text, time, peer)
            true
        }
    }

    private fun version(db: SQLiteDatabase, id: String): NoteVersion? = db.rawQuery(
        "SELECT changed_at_ms, origin, removed FROM own_notes WHERE id = ?", arrayOf(id)
    ).use { if (it.moveToFirst()) NoteVersion(it.getLong(0), it.getString(1), it.getInt(2) == 1) else null }

    private fun write(db: SQLiteDatabase, id: String, text: String?, time: Long, origin: String) {
        db.insertWithOnConflict("own_notes", null, ContentValues().apply {
            put("id", id)
            if (text == null) putNull("body") else put("body", ChatCipher.encrypt(db, text.encodeToByteArray(), CHAT, id, PURPOSE))
            put("changed_at_ms", time)
            put("origin", origin)
            put("removed", if (text == null) 1 else 0)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun self(db: SQLiteDatabase): String =
        db.rawQuery("SELECT fingerprint FROM local_identity", null).use { if (it.moveToFirst()) it.getString(0) else null }
            ?: throw Refused("Crea tu identidad de WESH primero.")

    companion object {
        internal const val CHAT = "own-notes"
        internal const val PURPOSE = "note"

        /** Called for every fresh one-to-one message. */
        fun onIncoming(store: ChatStore, peer: String, body: String) {
            val message = EverywhereSync.parse(body) ?: return
            runCatching { ChatEverywhere(store).apply(peer, message) }
        }

        fun send() {
            WeshNexus.appEngine?.flush()
            WeshContinuousService.flush()
        }
    }
}
