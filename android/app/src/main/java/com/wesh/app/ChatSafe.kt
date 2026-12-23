package com.wesh.app

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.wesh.app.nexus.SafeKind
import com.wesh.app.nexus.SafeLocation
import com.wesh.app.nexus.SafeMessage
import com.wesh.app.nexus.SafeModel
import java.util.UUID

/**
 * WESH Safe on this phone (WESH NEXT Block F): emergency contacts, meeting points and the person's
 * optional emergency information. Safe messages go through the normal chat outbox, so each one keeps
 * its own real delivery receipt and nothing claims help that nobody received.
 */
internal class ChatSafe(private val store: ChatStore) {
    data class Point(val id: String, val name: String, val note: String, val location: SafeLocation?, val created: Long)
    data class Sent(val peer: String, val alias: String, val message: ChatMessage)

    /** Verified, unblocked contacts the person marked as emergency contacts. */
    fun emergencyContacts(): List<ChatContact> {
        val marked = store.storage.readableDatabase.rawQuery(
            "SELECT conversation_id FROM chat_preferences WHERE emergency_at_ms IS NOT NULL", null
        ).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }
        return store.contacts().filter { !it.blocked && it.fingerprint in marked }
    }

    fun setEmergency(peer: String, on: Boolean) {
        store.write { db ->
            val chat = store.conversation(db, peer)
            check(!on || db.rawQuery("SELECT COUNT(*) FROM chat_preferences WHERE emergency_at_ms IS NOT NULL AND conversation_id != ?",
                arrayOf(chat)).use { it.moveToFirst(); it.getInt(0) } < MAX_CONTACTS) {
                "Puedes tener hasta $MAX_CONTACTS contactos de emergencia."
            }
            db.insertWithOnConflict("chat_preferences", null, ContentValues().apply { put("conversation_id", chat) },
                SQLiteDatabase.CONFLICT_IGNORE)
            db.update("chat_preferences", ContentValues().apply {
                if (on) put("emergency_at_ms", System.currentTimeMillis()) else putNull("emergency_at_ms")
            }, "conversation_id = ?", arrayOf(chat))
        }
    }

    /**
     * Queues one Safe message for each recipient. [to] null means every emergency contact. Returns
     * the queued messages; an empty list means nobody could be asked.
     */
    fun send(kind: SafeKind, note: String, title: String, location: SafeLocation?, info: Boolean, to: List<String>?): List<Sent> {
        val extra = if (info && (kind == SafeKind.SOS || kind == SafeKind.HELP)) profile()?.takeIf { it.isNotBlank() } else null
        val text = SafeModel.encode(SafeMessage(kind, title, listOfNotNull(note.trim().takeIf { it.isNotEmpty() },
            extra?.let { "Información de emergencia:\n$it" }).joinToString("\n\n"), location))
        require(text.toByteArray(Charsets.UTF_8).size <= 4096) { "El mensaje es demasiado largo." }
        val contacts = store.contacts().filter { !it.blocked }
        val targets = if (to == null) emergencyContacts() else to.distinct().map { peer ->
            contacts.firstOrNull { it.fingerprint == peer } ?: error("El contacto no existe.")
        }
        require(targets.size <= MAX_CONTACTS)
        return targets.map { Sent(it.fingerprint, it.alias, store.queue(it.fingerprint, text)) }
    }

    fun points(): List<Point> = store.storage.readableDatabase.rawQuery(
        "SELECT id, name, note, latitude, longitude, accuracy_m, created_at_ms FROM safe_points ORDER BY created_at_ms DESC", null
    ).use { c ->
        buildList {
            while (c.moveToNext()) add(Point(c.getString(0), c.getString(1), c.getString(2),
                if (c.isNull(3)) null else SafeLocation(c.getDouble(3), c.getDouble(4), if (c.isNull(5)) null else c.getInt(5), null),
                c.getLong(6)))
        }
    }

    fun addPoint(name: String, note: String, location: SafeLocation?): Point {
        // Encoding validates the name and note exactly as they will travel when shared.
        SafeModel.encode(SafeMessage(SafeKind.POINT, name, note, location))
        val point = Point(UUID.randomUUID().toString(), name.trim().replace('\n', ' '), note.trim(), location, System.currentTimeMillis())
        store.write { db ->
            check(db.rawQuery("SELECT COUNT(*) FROM safe_points", null).use { it.moveToFirst(); it.getInt(0) } < MAX_POINTS) {
                "Puedes guardar hasta $MAX_POINTS puntos de encuentro."
            }
            db.insertOrThrow("safe_points", null, ContentValues().apply {
                put("id", point.id); put("name", point.name); put("note", point.note)
                point.location?.let { put("latitude", it.latitude); put("longitude", it.longitude); it.accuracyM?.let { a -> put("accuracy_m", a) } }
                put("created_at_ms", point.created)
            })
        }
        return point
    }

    fun removePoint(id: String) = store.write { db -> db.delete("safe_points", "id = ?", arrayOf(id)) }

    fun point(id: String): Point = points().firstOrNull { it.id == id } ?: error("El punto ya no está.")

    /** The person's own emergency information, or null when they have not written any. */
    fun profile(): String? = store.storage.readableDatabase.rawQuery("SELECT body FROM safe_profile WHERE id = 1", null).use { c ->
        if (!c.moveToFirst()) null else ChatCipher.decrypt(c.getBlob(0), SAFE, PROFILE, PROFILE).decodeToString()
    }

    fun setProfile(text: String) {
        val clean = SafeModel.cleanInfo(text)
        store.write { db ->
            if (clean.isEmpty()) db.delete("safe_profile", "id = 1", null)
            else db.insertWithOnConflict("safe_profile", null, ContentValues().apply {
                put("id", 1)
                put("body", ChatCipher.encrypt(db, clean.encodeToByteArray(), SAFE, PROFILE, PROFILE))
                put("updated_at_ms", System.currentTimeMillis())
            }, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    companion object {
        const val MAX_CONTACTS = 20
        const val MAX_POINTS = 50
        private const val SAFE = "safe"
        private const val PROFILE = "profile"
    }
}
