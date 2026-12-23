package com.wesh.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.wesh.app.nexus.MediaDescriptor
import com.wesh.app.nexus.MediaInbox
import com.wesh.app.nexus.MediaLimits
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.BitSet

/**
 * Files attached to chat messages (WESH Media 1, WESH NEXT Block C).
 *
 * Every chunk is stored as its own AES-GCM file under the app's private storage, sealed with the same
 * Keystore key as the messages and bound to the conversation, the message and the chunk number. The
 * file name is sealed in SQLite. Nothing leaves the device unencrypted except inside the TLS session.
 */
internal class ChatMedia(context: Context, private val chats: ChatStore, folder: String = "media") {
    private val root = File(context.applicationContext.filesDir, folder)

    sealed interface Incoming {
        data class Receiving(val inbox: MediaInbox) : Incoming
        data object Complete : Incoming
        data object Refused : Incoming
        /** The person paused this download; keep what is stored and answer nothing. */
        data object Paused : Incoming
    }

    enum class Finish { DELIVERED, RETRY, REFUSED }

    /** Copies [input] into sealed chunks and queues a message for [peer]. */
    fun queue(peer: String, mime: String, name: String, input: InputStream): ChatMessage {
        require(MediaLimits.MIME.matches(mime))
        val staging = File(root, "staging-" + java.util.UUID.randomUUID()).apply { mkdirs() }
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            var index = 0
            val buffer = ByteArray(MediaLimits.CHUNK)
            // The message id is only known inside the transaction, so chunks are sealed after it.
            val parts = ArrayList<File>()
            while (true) {
                val read = fill(input, buffer)
                if (read <= 0) break
                size += read
                require(size <= MediaLimits.MAX_SIZE) { "El archivo supera 25 MB." }
                digest.update(buffer, 0, read)
                File(staging, "$index.raw").also { it.writeBytes(buffer.copyOf(read)); parts += it }
                index++
            }
            val descriptor = MediaDescriptor("pending", mime, name, size, digest.digest())
            return chats.queue(peer, name) { db, chat, id ->
                val folder = folder(chat, id).apply { mkdirs() }
                parts.forEachIndexed { i, part ->
                    File(folder, "$i").writeBytes(ChatCipher.encrypt(db, part.readBytes(), chat, id, "media:$i"))
                }
                insert(db, chat, id, descriptor, "sending", null)
            }.copy(media = ChatMediaInfo(mime, size, "sending", 0))
        } finally {
            staging.deleteRecursively()
        }
    }

    /** The offer for a queued outgoing file, or null when [messageId] carries no file. */
    fun offer(peer: String, messageId: String): WeshPacket.MediaOffer? = read(peer, messageId) { db, chat, row ->
        if (row.state != "sending") return@read null
        WeshPacket.MediaOffer(messageId, row.mime, name(chat, messageId, row.sealedName), row.size, row.sha256)
    }

    /** One chunk of an outgoing file, or null if the request does not fit it. */
    fun chunk(peer: String, messageId: String, index: Int): ByteArray? = read(peer, messageId) { _, chat, row ->
        if (row.state != "sending" || index !in 0 until MediaLimits.chunks(row.size)) return@read null
        val file = File(folder(chat, messageId), "$index").takeIf(File::isFile) ?: return@read null
        ChatCipher.decrypt(file.readBytes(), chat, messageId, "media:$index")
    }

    /** Accepts an offer from a trusted contact, within quotas, or reports what to answer. */
    fun incoming(peer: String, offer: WeshPacket.MediaOffer): Incoming {
        val descriptor = runCatching { MediaDescriptor(offer.id, offer.mime, offer.name, offer.size, offer.sha256) }
            .getOrNull() ?: return Incoming.Refused
        read(peer, offer.id) { _, _, row ->
            return when {
                !row.sha256.contentEquals(offer.sha256) || row.size != offer.size -> Incoming.Refused
                row.state == "complete" -> Incoming.Complete
                row.state == "receiving" -> Incoming.Receiving(MediaInbox(descriptor, row.have))
                row.state == "paused" -> Incoming.Paused
                else -> Incoming.Refused
            }
        }
        if (!roomFor(peer, offer.size)) return Incoming.Refused
        val created = runCatching {
            chats.receive(peer, offer.id, offer.name) { db, chat -> insert(db, chat, offer.id, descriptor, "receiving", null) }
        }.getOrDefault(false)
        return if (created) Incoming.Receiving(MediaInbox(descriptor)) else Incoming.Refused
    }

    /** Seals one received chunk and remembers which chunks are already here. */
    fun store(peer: String, messageId: String, index: Int, data: ByteArray, have: ByteArray) {
        chats.write { db ->
            val chat = chats.conversation(db, peer)
            File(folder(chat, messageId).apply { mkdirs() }, "$index")
                .writeBytes(ChatCipher.encrypt(db, data, chat, messageId, "media:$index"))
            db.update("media", ContentValues().apply { put("have", have) },
                "conversation_id = ? AND message_id = ? AND state = 'receiving'", arrayOf(chat, messageId))
        }
    }

    /** Checks the whole file against the announced hash once every chunk arrived. */
    fun finish(peer: String, messageId: String): Finish = chats.write { db ->
        val chat = chats.conversation(db, peer)
        val row = row(db, chat, messageId) ?: return@write Finish.REFUSED
        val digest = MessageDigest.getInstance("SHA-256")
        val folder = folder(chat, messageId)
        val intact = runCatching {
            for (i in 0 until MediaLimits.chunks(row.size)) {
                digest.update(ChatCipher.decrypt(File(folder, "$i").readBytes(), chat, messageId, "media:$i"))
            }
            digest.digest().contentEquals(row.sha256)
        }.getOrDefault(false)
        val values = ContentValues()
        val result = when {
            intact -> Finish.DELIVERED.also { values.put("state", "complete"); values.putNull("have") }
            row.attempts >= 1 -> Finish.REFUSED.also { values.put("state", "refused"); values.putNull("have") }
            else -> Finish.RETRY.also { values.put("attempts", row.attempts + 1); values.putNull("have") }
        }
        if (!intact) folder.deleteRecursively()
        db.update("media", values, "conversation_id = ? AND message_id = ?", arrayOf(chat, messageId))
        result
    }

    /** The receiver will not take the file: it stops travelling and shows as not delivered. */
    fun refused(peer: String, messageId: String) {
        chats.write { db ->
            val chat = chats.conversation(db, peer, allowBlocked = true)
            val changed = db.update("media", ContentValues().apply { put("state", "refused") },
                "conversation_id = ? AND message_id = ? AND state = 'sending'", arrayOf(chat, messageId))
            if (changed > 0) db.delete("outbox", "conversation_id = ? AND message_id = ?", arrayOf(chat, messageId))
        }
    }

    /**
     * WESH Drop cancel, from either side. An outgoing file stops being offered; an incoming one stops
     * being pulled. The sealed chunks are deleted to free the space. Returns true if anything changed.
     */
    fun cancel(peer: String, messageId: String): Boolean = chats.write { db ->
        val chat = chats.conversation(db, peer, allowBlocked = true)
        val changed = db.update("media", ContentValues().apply { put("state", "cancelled"); putNull("have") },
            "conversation_id = ? AND message_id = ? AND state IN ('sending', 'receiving', 'paused')", arrayOf(chat, messageId))
        if (changed > 0) {
            db.delete("outbox", "conversation_id = ? AND message_id = ?", arrayOf(chat, messageId))
            folder(chat, messageId).deleteRecursively()
        }
        changed > 0
    }

    /** Deletes a file's chunks when its message is deleted. Runs inside the caller's transaction. */
    internal fun erase(db: SQLiteDatabase, chat: String, messageId: String) {
        db.update("media", ContentValues().apply { put("state", "cancelled"); putNull("have") },
            "conversation_id = ? AND message_id = ?", arrayOf(chat, messageId))
        folder(chat, messageId).deleteRecursively()
    }

    /**
     * A received once-only voice note is being played: from now on it can't be played, opened or
     * exported again here. Its sealed chunks are deleted; the caller already holds the one copy that
     * plays. Returns false when [messageId] is not such a note or was already played.
     */
    fun consume(peer: String, messageId: String): Boolean = chats.write { db ->
        val chat = chats.conversation(db, peer, allowBlocked = true)
        val changed = db.update("media", ContentValues().apply { put("played_at_ms", System.currentTimeMillis()) },
            "conversation_id = ? AND message_id = ? AND state = 'complete' AND mime IN (?, ?) AND played_at_ms IS NULL " +
                "AND EXISTS (SELECT 1 FROM messages x WHERE x.conversation_id = media.conversation_id " +
                "AND x.id = media.message_id AND x.direction = 'incoming')",
            arrayOf(chat, messageId, MediaLimits.ONCE_MIME, MediaLimits.ONCE_IMAGE_MIME))
        if (changed > 0) folder(chat, messageId).deleteRecursively()
        changed > 0
    }

    /**
     * The other phone says it heard or saw a once-only file this phone sent. Its copy here is deleted
     * too and stops being offered. Runs inside the caller's transaction. False if it isn't such a file.
     */
    internal fun playedThere(db: SQLiteDatabase, chat: String, messageId: String): Boolean {
        val changed = db.update("media", ContentValues().apply { put("played_at_ms", System.currentTimeMillis()) },
            "conversation_id = ? AND message_id = ? AND mime IN (?, ?) AND played_at_ms IS NULL " +
                "AND EXISTS (SELECT 1 FROM messages x WHERE x.conversation_id = media.conversation_id " +
                "AND x.id = media.message_id AND x.direction = 'outgoing')",
            arrayOf(chat, messageId, MediaLimits.ONCE_MIME, MediaLimits.ONCE_IMAGE_MIME))
        if (changed > 0) folder(chat, messageId).deleteRecursively()
        return changed > 0
    }

    /** Pauses or resumes an incoming download. What already arrived stays. */
    fun pause(peer: String, messageId: String, paused: Boolean): Boolean = chats.write { db ->
        val chat = chats.conversation(db, peer, allowBlocked = true)
        db.update("media", ContentValues().apply { put("state", if (paused) "paused" else "receiving") },
            "conversation_id = ? AND message_id = ? AND state = ?",
            arrayOf(chat, messageId, if (paused) "receiving" else "paused")) > 0
    }

    /** True while an incoming file should keep being pulled. */
    fun wanted(peer: String, messageId: String): Boolean = read(peer, messageId) { _, _, row -> row.state == "receiving" } == true

    fun paused(peer: String, messageId: String): Boolean = read(peer, messageId) { _, _, row -> row.state == "paused" } == true

    /** Paused or cancelled here: chunks still in flight are dropped quietly. */
    fun halted(peer: String, messageId: String): Boolean =
        read(peer, messageId) { _, _, row -> row.state == "paused" || row.state == "cancelled" } == true

    /** True when this phone withdrew an outgoing file, so a request for it gets [WeshPacket.MediaRefused]. */
    fun withdrawn(peer: String, messageId: String): Boolean =
        read(peer, messageId) { _, _, row -> row.state == "cancelled" } == true

    /** The other phone will not take or no longer sends [messageId]. */
    fun stopped(peer: String, messageId: String) {
        refused(peer, messageId)
        chats.write { db ->
            val chat = chats.conversation(db, peer, allowBlocked = true)
            if (db.update("media", ContentValues().apply { put("state", "cancelled"); putNull("have") },
                    "conversation_id = ? AND message_id = ? AND state IN ('receiving', 'paused')", arrayOf(chat, messageId)) > 0)
                folder(chat, messageId).deleteRecursively()
        }
    }

    /** Decrypts a complete file (or an outgoing one) into [target]. */
    fun export(peer: String, messageId: String, target: File): Pair<String, String>? = read(peer, messageId) { _, chat, row ->
        if (row.state != "complete" && row.state != "sending" && row.state != "refused") return@read null
        if (row.played) return@read null
        val folder = folder(chat, messageId)
        target.outputStream().use { out ->
            for (i in 0 until MediaLimits.chunks(row.size)) {
                out.write(ChatCipher.decrypt(File(folder, "$i").readBytes(), chat, messageId, "media:$i"))
            }
        }
        row.mime to name(chat, messageId, row.sealedName)
    }

    private class Row(val mime: String, val sealedName: ByteArray, val size: Long, val sha256: ByteArray,
        val have: ByteArray?, val state: String, val attempts: Int, val played: Boolean)

    private inline fun <T> read(peer: String, messageId: String, block: (SQLiteDatabase, String, Row) -> T): T? {
        val db = chats.storage.readableDatabase
        val chat = runCatching { chats.conversation(db, peer) }.getOrNull() ?: return null
        val row = row(db, chat, messageId) ?: return null
        return block(db, chat, row)
    }

    private fun row(db: SQLiteDatabase, chat: String, messageId: String): Row? = db.rawQuery(
        "SELECT mime, name, size, sha256, have, state, attempts, played_at_ms FROM media WHERE conversation_id = ? AND message_id = ?",
        arrayOf(chat, messageId)
    ).use {
        if (!it.moveToFirst()) null
        else Row(it.getString(0), it.getBlob(1), it.getLong(2), it.getBlob(3),
            if (it.isNull(4)) null else it.getBlob(4), it.getString(5), it.getInt(6), !it.isNull(7))
    }

    private fun insert(db: SQLiteDatabase, chat: String, id: String, descriptor: MediaDescriptor, state: String, have: ByteArray?) {
        db.insertOrThrow("media", null, ContentValues().apply {
            put("conversation_id", chat)
            put("message_id", id)
            put("mime", descriptor.mime)
            put("name", ChatCipher.encrypt(db, descriptor.name.encodeToByteArray(), chat, id, "media-name"))
            put("size", descriptor.size)
            put("sha256", descriptor.sha256)
            put("state", state)
            if (have != null) put("have", have)
        })
    }

    private fun name(chat: String, id: String, sealed: ByteArray) =
        ChatCipher.decrypt(sealed, chat, id, "media-name").decodeToString()

    /** Incoming files: 200 MB per contact, 500 MB in total, and 100 MB of free space left over. */
    private fun roomFor(peer: String, size: Long): Boolean {
        val db = chats.storage.readableDatabase
        val chat = runCatching { chats.conversation(db, peer) }.getOrNull() ?: return false
        fun total(where: String, vararg args: String) = db.rawQuery(
            "SELECT COALESCE(SUM(m.size), 0) FROM media m JOIN messages x ON x.conversation_id = m.conversation_id " +
                "AND x.id = m.message_id WHERE x.direction = 'incoming' AND m.state NOT IN ('refused', 'cancelled') " +
                "AND m.played_at_ms IS NULL $where", args
        ).use { it.moveToFirst(); it.getLong(0) }
        return total("AND m.conversation_id = ?", chat) + size <= PER_CONTACT &&
            total("") + size <= TOTAL && root.apply { mkdirs() }.usableSpace > size + RESERVE
    }

    private fun fill(input: InputStream, buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val count = input.read(buffer, total, buffer.size - total)
            if (count < 0) break
            total += count
        }
        return total
    }

    private fun folder(chat: String, id: String) = File(File(root, chat), id)

    companion object {
        private const val PER_CONTACT = 200L * 1024 * 1024
        private const val TOTAL = 500L * 1024 * 1024
        private const val RESERVE = 100L * 1024 * 1024

        fun info(mime: String, size: Long, state: String, have: ByteArray?): ChatMediaInfo {
            val received = when (state) {
                "complete" -> size
                "receiving", "paused" -> have?.let { bits ->
                    val set = BitSet.valueOf(bits)
                    (0 until MediaLimits.chunks(size)).filter(set::get).sumOf {
                        if (it < MediaLimits.chunks(size) - 1) MediaLimits.CHUNK.toLong()
                        else size - it.toLong() * MediaLimits.CHUNK
                    }
                } ?: 0L
                else -> 0L
            }
            return ChatMediaInfo(mime, size, state, received)
        }
    }
}
