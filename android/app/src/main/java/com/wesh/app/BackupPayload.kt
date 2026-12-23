package com.wesh.app

import com.wesh.app.nexus.EverywhereSync
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/**
 * What a WESH Everywhere backup holds, before BackupFormat seals it: contacts with their public keys,
 * the text of one-to-one chats and the person's notes. Nothing private from Android Keystore is in it, because those
 * keys can't leave the phone. That is why a restored contact comes back unverified: the person has
 * to meet them again, and their history appears once both phones verify each other.
 */
internal data class BackupContact(val fingerprint: String, val publicKey: ByteArray, val alias: String, val blocked: Boolean)

internal data class BackupMessage(
    val peer: String, val id: String, val outgoing: Boolean, val body: String, val time: Long,
    val replyTo: String?, val delivered: Boolean
)

internal data class BackupNote(val id: String, val text: String, val changedAtMs: Long)

internal data class BackupContent(
    val createdAtMs: Long, val alias: String?, val contacts: List<BackupContact>, val messages: List<BackupMessage>,
    val notes: List<BackupNote> = emptyList()
)

internal object BackupPayload {
    const val VERSION = 1
    const val MAX_CONTACTS = 5_000
    const val MAX_MESSAGES = 200_000
    private val fingerprint = Regex("[0-9a-f]{64}")
    private val messageId = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

    fun encode(content: BackupContent): ByteArray {
        val root = JSONObject()
            .put("format", "wesh-backup")
            .put("version", VERSION)
            .put("created_at_ms", content.createdAtMs)
        content.alias?.let { root.put("alias", it) }
        root.put("contacts", JSONArray().apply {
            content.contacts.forEach {
                put(JSONObject().put("fingerprint", it.fingerprint).put("public_key", hex(it.publicKey))
                    .put("alias", it.alias).put("blocked", it.blocked))
            }
        })
        root.put("messages", JSONArray().apply {
            content.messages.forEach {
                put(JSONObject().put("peer", it.peer).put("id", it.id)
                    .put("direction", if (it.outgoing) "outgoing" else "incoming")
                    .put("body", it.body).put("time", it.time).put("delivered", it.delivered)
                    .apply { it.replyTo?.let { reply -> put("reply_to", reply) } })
            }
        })
        root.put("notes", JSONArray().apply {
            content.notes.forEach { put(JSONObject().put("id", it.id).put("text", it.text).put("changed_at_ms", it.changedAtMs)) }
        })
        return root.toString().encodeToByteArray()
    }

    /** Reads and checks everything. A file that isn't exactly what WESH writes is refused whole. */
    fun decode(bytes: ByteArray): BackupContent {
        val root = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
        require(root.optString("format") == "wesh-backup") { "Este archivo no es una copia de seguridad de WESH." }
        require(root.optInt("version") == VERSION) { "Esta copia es de otra versión de WESH. Actualiza la app." }
        val contacts = root.getJSONArray("contacts")
        val messages = root.getJSONArray("messages")
        require(contacts.length() <= MAX_CONTACTS && messages.length() <= MAX_MESSAGES) { "La copia es demasiado grande." }
        val people = (0 until contacts.length()).map { index ->
            val item = contacts.getJSONObject(index)
            val key = unhex(item.getString("public_key"))
            val print = item.getString("fingerprint")
            require(fingerprint.matches(print) && key.size in 1..256 && sha256(key) == print) { "Un contacto de la copia no coincide con su clave." }
            val alias = item.getString("alias")
            require(alias.isNotBlank() && alias.length <= 18 && alias.none(Char::isISOControl)) { "Un contacto de la copia tiene un nombre no válido." }
            BackupContact(print, key, alias, item.optBoolean("blocked", false))
        }.distinctBy { it.fingerprint }
        val known = people.mapTo(HashSet()) { it.fingerprint }
        val texts = (0 until messages.length()).map { index ->
            val item = messages.getJSONObject(index)
            val direction = item.getString("direction")
            val body = item.getString("body")
            val reply = item.optString("reply_to", "").ifEmpty { null }
            val peer = item.getString("peer")
            val id = item.getString("id")
            require(peer in known && messageId.matches(id) && direction in setOf("incoming", "outgoing")) { "Un mensaje de la copia no es válido." }
            require(body.isNotBlank() && body.encodeToByteArray().size <= 4096) { "Un mensaje de la copia no es válido." }
            require(reply == null || messageId.matches(reply)) { "Un mensaje de la copia no es válido." }
            val time = item.getLong("time")
            require(time >= 0) { "Un mensaje de la copia no es válido." }
            BackupMessage(peer, id, direction == "outgoing", body, time, reply, item.optBoolean("delivered", false))
        }
        val noteList = root.optJSONArray("notes") ?: JSONArray()
        require(noteList.length() <= EverywhereSync.MAX_NOTES) { "La copia tiene demasiadas notas." }
        val notes = (0 until noteList.length()).map { index ->
            val item = noteList.getJSONObject(index)
            val note = BackupNote(item.getString("id"), item.getString("text"), item.getLong("changed_at_ms"))
            require(EverywhereSync.validId(note.id) && EverywhereSync.noteFits(note.text) && note.changedAtMs >= 0) { "Una nota de la copia no es válida." }
            note
        }.distinctBy { it.id }
        val alias = root.optString("alias", "").takeIf { it.isNotBlank() && it.length <= 18 }
        return BackupContent(root.optLong("created_at_ms", 0L).coerceAtLeast(0L), alias, people, texts, notes)
    }

    fun sha256(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun unhex(text: String): ByteArray {
        require(text.length % 2 == 0 && text.length <= 512 && text.all { it in '0'..'9' || it in 'a'..'f' }) { "Clave no válida." }
        return ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
