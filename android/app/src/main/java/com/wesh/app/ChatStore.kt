package com.wesh.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.Closeable
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class ChatContact(
    val fingerprint: String,
    val alias: String,
    val publicKey: ByteArray,
    val blocked: Boolean
)

internal data class ChatMessage(
    val id: String,
    val body: String,
    val outgoing: Boolean,
    val delivered: Boolean,
    val time: Long,
    /** Set when the message carries a file (WESH Media 1). */
    val media: ChatMediaInfo? = null,
    /** WESH Content 1: the message this one answers, and what happened to it afterwards. */
    val replyTo: String? = null,
    val edited: Boolean = false,
    val deleted: Boolean = false,
    /** A message the person scheduled: it leaves this phone at this time, or later if no one is reachable then. */
    val scheduledFor: Long? = null
)

internal data class ChatMediaInfo(val mime: String, val size: Long, val state: String, val receivedBytes: Long,
    val played: Boolean = false)

internal class ChatStore(context: Context, databaseName: String = "wesh.db") : Closeable {
    internal val storage = WeshDatabase(context.applicationContext, databaseName)
    private val fingerprintPattern = Regex("[0-9a-f]{64}")
    private val messageIdPattern = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

    fun trust(peerFingerprint: String, publicKey: ByteArray, alias: String) {
        require(fingerprintPattern.matches(peerFingerprint))
        require(publicKey.isNotEmpty() && publicKey.size <= 256)
        require(alias.isNotBlank() && alias.length <= 18 && alias.none(Char::isISOControl))
        val computedFingerprint = MessageDigest.getInstance("SHA-256").digest(publicKey)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        require(computedFingerprint == peerFingerprint)
        write { db ->
            val isSelf = db.rawQuery(
                "SELECT 1 FROM local_identity WHERE fingerprint = ?", arrayOf(peerFingerprint)
            ).use { it.moveToFirst() }
            require(!isSelf)
            val existing = db.rawQuery(
                "SELECT public_key, blocked_at_ms FROM contacts WHERE fingerprint = ?",
                arrayOf(peerFingerprint)
            ).use {
                if (it.moveToFirst()) {
                    check(it.isNull(1) && it.getBlob(0).contentEquals(publicKey)) {
                        "El contacto está bloqueado o la clave no coincide."
                    }
                    true
                } else false
            }
            val values = ContentValues().apply {
                put("display_name", alias)
                put("verified_at_ms", System.currentTimeMillis())
            }
            if (existing) {
                db.update("contacts", values, "fingerprint = ?", arrayOf(peerFingerprint))
            } else {
                values.put("fingerprint", peerFingerprint)
                values.put("public_key", publicKey)
                db.insertOrThrow("contacts", null, values)
            }
            db.insertWithOnConflict("conversations", null, ContentValues().apply {
                put("id", peerFingerprint)
                put("peer_fingerprint", peerFingerprint)
                put("created_at_ms", System.currentTimeMillis())
            }, SQLiteDatabase.CONFLICT_IGNORE)
        }
    }

    fun contacts(): List<ChatContact> = storage.readableDatabase.rawQuery(
        """SELECT fingerprint, display_name, public_key, blocked_at_ms FROM contacts
            WHERE verified_at_ms IS NOT NULL
            ORDER BY display_name, fingerprint""", null
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                add(ChatContact(cursor.getString(0), cursor.getString(1), cursor.getBlob(2), !cursor.isNull(3)))
            }
        }
    }

    fun setBlocked(peerFingerprint: String, blocked: Boolean) {
        require(fingerprintPattern.matches(peerFingerprint))
        write { db ->
            val values = ContentValues().apply {
                if (blocked) put("blocked_at_ms", System.currentTimeMillis()) else putNull("blocked_at_ms")
            }
            check(db.update("contacts", values, "fingerprint = ? AND verified_at_ms IS NOT NULL",
                arrayOf(peerFingerprint)) == 1) { "El contacto no existe." }
        }
    }

    /**
     * Queues a message. With [sendAt] in the future it is scheduled: it waits on this phone and no
     * session, relay or Always On sees it until then (every reader of the queue checks the time).
     */
    fun queue(peerFingerprint: String, body: String, replyTo: String? = null, sendAt: Long? = null,
        extra: ((SQLiteDatabase, String, String) -> Unit)? = null): ChatMessage {
        val bytes = messageBytes(body)
        replyTo?.let { require(messageIdPattern.matches(it)) }
        return write { db ->
            val chat = conversation(db, peerFingerprint)
            val id = UUID.randomUUID().toString()
            val now = System.currentTimeMillis()
            val time = sendAt?.takeIf { it > now } ?: now
            insertMessage(db, chat, id, "outgoing", bytes, time, replyTo)
            db.insertOrThrow("outbox", null, ContentValues().apply {
                put("conversation_id", chat)
                put("message_id", id)
                put("next_attempt_at_ms", time)
            })
            extra?.invoke(db, chat, id)
            ChatMessage(id, body, outgoing = true, delivered = false, time = time, replyTo = replyTo,
                scheduledFor = time.takeIf { it > now })
        }
    }

    /** Takes back a scheduled message that has not left yet. False when it already went out. */
    fun cancelScheduled(peerFingerprint: String, id: String): Boolean = write { db ->
        require(messageIdPattern.matches(id))
        val chat = conversation(db, peerFingerprint)
        // A retry also pushes next_attempt_at_ms ahead, so only a message dated in the future counts as scheduled.
        val waiting = db.rawQuery(
            """SELECT 1 FROM outbox o JOIN messages m ON m.conversation_id = o.conversation_id AND m.id = o.message_id
                WHERE o.conversation_id = ? AND o.message_id = ? AND m.direction = 'outgoing' AND m.recorded_at_ms > ?""",
            arrayOf(chat, id, System.currentTimeMillis().toString())
        ).use { it.moveToFirst() }
        if (!waiting) return@write false
        db.delete("outbox", "conversation_id = ? AND message_id = ?", arrayOf(chat, id))
        db.delete("messages", "conversation_id = ? AND id = ? AND direction = 'outgoing'", arrayOf(chat, id)) == 1
    }

    /** Messages still waiting for a receipt. Expired ones stay visible in the chat but stop travelling. */
    fun pending(peerFingerprint: String): List<ChatMessage> {
        val now = System.currentTimeMillis()
        // WESH Safe: a request for help goes before older chat messages waiting for the same person.
        return readMessages(peerFingerprint, true).filterNot { com.wesh.app.nexus.CourierStatus.expired(it.time, now) }
            .sortedBy { if (com.wesh.app.nexus.SafeModel.parse(it.body)?.kind?.urgent == true) 0 else 1 }
    }

    fun messages(peerFingerprint: String): List<ChatMessage> = readMessages(peerFingerprint, false)

    /** Every message with a file in a chat, newest first, for the chat's gallery. */
    fun mediaMessages(peerFingerprint: String): List<ChatMessage> =
        readMessages(peerFingerprint, false, mediaOnly = true).asReversed()

    fun receive(peerFingerprint: String, id: String, body: String, replyTo: String? = null,
        extra: ((SQLiteDatabase, String) -> Unit)? = null): Boolean {
        require(messageIdPattern.matches(id))
        replyTo?.let { require(messageIdPattern.matches(it)) }
        val bytes = messageBytes(body)
        return write { db ->
            val chat = conversation(db, peerFingerprint)
            db.rawQuery(
                """SELECT direction, body, edited_at_ms IS NOT NULL OR deleted_at_ms IS NOT NULL OR hidden_at_ms IS NOT NULL
                    FROM messages WHERE conversation_id = ? AND id = ?""",
                arrayOf(chat, id)
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    if (cursor.getString(0) != "incoming") return@write false
                    // A late copy of a message that was edited or deleted since is acknowledged, never restored.
                    if (cursor.getInt(2) == 1) return@write true
                    val stored = ChatCipher.decrypt(cursor.getBlob(1), chat, id, "incoming")
                    return@write stored.contentEquals(bytes)
                }
            }
            // Reject new traffic at a bounded quota; never delete prior user data.
            val peerCount = db.rawQuery("SELECT COUNT(*) FROM messages WHERE conversation_id=? AND direction='incoming'", arrayOf(chat)).use { it.moveToFirst(); it.getLong(0) }
            if (peerCount >= 5000) return@write false
            val total = db.rawQuery("SELECT COUNT(*) FROM messages WHERE direction='incoming'", null).use { it.moveToFirst(); it.getLong(0) }
            if (total >= 50000) return@write false
            insertMessage(db, chat, id, "incoming", bytes, System.currentTimeMillis(), replyTo)
            extra?.invoke(db, chat)
            true
        }
    }

    fun acknowledge(peerFingerprint: String, id: String): Boolean {
        require(messageIdPattern.matches(id))
        return write { db ->
            val chat = conversation(db, peerFingerprint)
            val outgoing = db.rawQuery(
                "SELECT 1 FROM messages WHERE conversation_id = ? AND id = ? AND direction = 'outgoing'",
                arrayOf(chat, id)
            ).use { it.moveToFirst() }
            if (!outgoing) return@write false
            db.insertWithOnConflict("receipts", null, ContentValues().apply {
                put("conversation_id", chat)
                put("message_id", id)
                put("kind", "delivered")
                put("recorded_at_ms", System.currentTimeMillis())
            }, SQLiteDatabase.CONFLICT_IGNORE)
            db.delete("outbox", "conversation_id = ? AND message_id = ?", arrayOf(chat, id))
            true
        }
    }

    private fun readMessages(peerFingerprint: String, pendingOnly: Boolean, mediaOnly: Boolean = false): List<ChatMessage> {
        val db = storage.readableDatabase
        val chat = conversation(db, peerFingerprint, allowBlocked = !pendingOnly)
        val queued = if (pendingOnly) {
            """JOIN outbox q ON q.conversation_id = m.conversation_id AND q.message_id = m.id
                AND q.next_attempt_at_ms <= ? AND m.direction = 'outgoing'"""
        } else ""
        val args = if (pendingOnly) arrayOf(System.currentTimeMillis().toString(), chat, "true")
            else arrayOf(chat, "false")
        val sort = if (pendingOnly) "ASC" else "DESC"
        val now = System.currentTimeMillis()
        return db.rawQuery(
            """SELECT m.id, m.direction, m.body, m.recorded_at_ms, r.kind, md.mime, md.size, md.state, md.have,
                    m.reply_to, m.edited_at_ms, m.deleted_at_ms, md.played_at_ms,
                    CASE WHEN m.direction = 'outgoing' AND m.recorded_at_ms > $now AND EXISTS (SELECT 1 FROM outbox s
                        WHERE s.conversation_id = m.conversation_id AND s.message_id = m.id) THEN m.recorded_at_ms END
                FROM messages m $queued
                LEFT JOIN receipts r ON r.conversation_id = m.conversation_id AND r.message_id = m.id
                    AND r.kind = 'delivered'
                LEFT JOIN media md ON md.conversation_id = m.conversation_id AND md.message_id = m.id
                WHERE m.conversation_id = ? AND m.hidden_at_ms IS NULL
                    AND (m.deleted_at_ms IS NULL OR ? = 'false')
                    ${if (mediaOnly) "AND md.message_id IS NOT NULL AND m.deleted_at_ms IS NULL" else ""}
                ORDER BY m.recorded_at_ms $sort, m.id $sort LIMIT ${if (mediaOnly) 1000 else 100}""", args
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    val direction = cursor.getString(1)
                    val deleted = !cursor.isNull(11)
                    add(ChatMessage(
                        id,
                        if (deleted) "" else ChatCipher.decrypt(cursor.getBlob(2), chat, id, direction).decodeToString(
                            throwOnInvalidSequence = true
                        ),
                        outgoing = direction == "outgoing",
                        delivered = !cursor.isNull(4),
                        time = cursor.getLong(3),
                        media = if (cursor.isNull(5)) null else ChatMedia.info(
                            cursor.getString(5), cursor.getLong(6), cursor.getString(7),
                            if (cursor.isNull(8)) null else cursor.getBlob(8)).copy(played = !cursor.isNull(12)),
                        replyTo = cursor.getString(9),
                        edited = !cursor.isNull(10),
                        deleted = deleted,
                        scheduledFor = if (cursor.isNull(13)) null else cursor.getLong(13)
                    ))
                }
            }.let { if (pendingOnly) it else it.asReversed() }
        }
    }

    private fun insertMessage(
        db: SQLiteDatabase, chat: String, id: String, direction: String, bytes: ByteArray, time: Long,
        replyTo: String? = null
    ) {
        val encrypted = ChatCipher.encrypt(db, bytes, chat, id, direction)
        // Temporary messages: each phone applies the chat's timer as it stands when it stores the message.
        val timer = db.rawQuery("SELECT timer_s FROM chat_preferences WHERE conversation_id = ?", arrayOf(chat))
            .use { if (it.moveToFirst()) it.getLong(0) else 0L }
        db.insertOrThrow("messages", null, ContentValues().apply {
            if (timer > 0) put("expires_at_ms", time + timer * 1000)
            put("conversation_id", chat)
            put("id", id)
            put("direction", direction)
            put("body", encrypted)
            put("body_format", 1)
            put("recorded_at_ms", time)
            if (replyTo != null) put("reply_to", replyTo)
        })
    }

    internal fun conversation(db: SQLiteDatabase, fingerprint: String, allowBlocked: Boolean = false): String {
        require(fingerprintPattern.matches(fingerprint))
        return db.rawQuery(
            """SELECT c.id FROM conversations c JOIN contacts p ON p.fingerprint = c.peer_fingerprint
                WHERE p.fingerprint = ? AND p.verified_at_ms IS NOT NULL
                    AND (p.blocked_at_ms IS NULL OR ? = 'true')""",
            arrayOf(fingerprint, allowBlocked.toString())
        ).use {
            check(it.moveToFirst()) { "La conversación requiere un contacto verificado." }
            it.getString(0)
        }
    }

    internal fun messageBytes(body: String): ByteArray {
        require(body.isNotBlank())
        return body.encodeToByteArray(throwOnInvalidSequence = true).also {
            require(it.size <= 4096)
        }
    }

    internal fun <T> write(block: (SQLiteDatabase) -> T): T {
        val db = storage.writableDatabase
        db.beginTransaction()
        try {
            val result = block(db)
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    override fun close() = storage.close()
}

internal object ChatCipher {
    private const val KEY_NAME = "wesh.chat.storage.v1"
    private const val IV_LENGTH = 12
    private const val TAG_LENGTH_BITS = 128
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    fun encrypt(db: SQLiteDatabase, bytes: ByteArray, chat: String, id: String, purpose: String): ByteArray =
        encrypt(loadKey(db), bytes, chat, id, purpose)

    private fun encrypt(key: SecretKey, bytes: ByteArray, chat: String, id: String, purpose: String): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        check(cipher.iv.size == IV_LENGTH) { "Android Keystore devolvió un IV inesperado." }
        cipher.updateAAD(metadata(chat, id, purpose))
        return cipher.iv + cipher.doFinal(bytes)
    }

    fun decrypt(bytes: ByteArray, chat: String, id: String, purpose: String): ByteArray {
        check(bytes.size >= IV_LENGTH + TAG_LENGTH_BITS / Byte.SIZE_BITS) {
            "El mensaje cifrado está incompleto."
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, loadKey(), GCMParameterSpec(TAG_LENGTH_BITS, bytes, 0, IV_LENGTH))
        cipher.updateAAD(metadata(chat, id, purpose))
        return cipher.doFinal(bytes, IV_LENGTH, bytes.size - IV_LENGTH)
    }

    private fun metadata(chat: String, id: String, purpose: String): ByteArray =
        listOf("wesh.chat.storage.v1", chat, id, purpose).joinToString("") {
            "${it.length}:$it"
        }.encodeToByteArray()

    private fun loadKey(db: SQLiteDatabase? = null): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        keyStore.getKey(KEY_NAME, null)?.let { return it as SecretKey }
        check(db != null && !db.rawQuery(
            """SELECT 1 WHERE EXISTS (SELECT 1 FROM messages WHERE body_format = 1)
                OR EXISTS (SELECT 1 FROM private_zones WHERE notes IS NOT NULL)
                OR EXISTS (SELECT 1 FROM zone_ops)
                OR EXISTS (SELECT 1 FROM safe_profile)
                OR EXISTS (SELECT 1 FROM own_notes WHERE body IS NOT NULL)""", null
        ).use { it.moveToFirst() }) { "Falta la clave local de los mensajes cifrados." }
        val config = KeyGenParameterSpec.Builder(
            KEY_NAME, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        ).setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(config)
            generateKey()
        }
    }

    private data class LegacyMessage(
        val conversation: String,
        val id: String,
        val direction: String,
        val body: ByteArray,
        val envelope: ByteArray?
    )

    fun migrateLegacyRows(db: SQLiteDatabase) {
        var key: SecretKey? = null
        while (true) {
            val messages = db.rawQuery(
                """SELECT m.conversation_id, m.id, m.direction, m.body, q.legacy_envelope
                    FROM messages m LEFT JOIN outbox q
                    ON q.conversation_id = m.conversation_id AND q.message_id = m.id
                    WHERE m.body_format = 0
                    ORDER BY m.conversation_id, m.id LIMIT 25""", null
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        add(LegacyMessage(
                            cursor.getString(0), cursor.getString(1), cursor.getString(2), cursor.getBlob(3),
                            if (cursor.isNull(4)) null else cursor.getBlob(4)
                        ))
                    }
                }
            }
            if (messages.isEmpty()) return
            val activeKey = key ?: loadKey(db).also { key = it }
            for (message in messages) {
                val args = arrayOf(message.conversation, message.id)
                val where = "conversation_id = ? AND message_id = ?"
                db.update("messages", ContentValues().apply {
                    put("body", encrypt(activeKey, message.body, message.conversation, message.id, message.direction))
                    put("body_format", 1)
                }, "conversation_id = ? AND id = ?", args)
                message.envelope?.let { envelope ->
                    db.update("outbox", ContentValues().apply {
                        put("legacy_envelope", encrypt(activeKey, envelope, message.conversation, message.id, "legacy-envelope"))
                    }, where, args)
                }
            }
        }
    }
}
