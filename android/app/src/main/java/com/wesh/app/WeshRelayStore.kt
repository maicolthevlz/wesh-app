package com.wesh.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.Closeable
import java.security.MessageDigest

internal data class RelayEntry(
    val id: String,
    val sender: String,
    val recipient: String,
    val expiresAt: Long,
    val maxHops: Int,
    val remainingHops: Int,
    val encoded: ByteArray,
    val createdAt: Long,
    /** HyperMesh 2.0 copy budget this phone still holds; 0 keeps the envelope only for deduplication. */
    val copies: Int = 1
)

internal data class RelayStats(val queued: Int, val bytes: Long, val seen: Int)

internal enum class RelayPutResult {
    STORED, DUPLICATE, REJECTED
}

/**
 * Durable encrypted relay queue. The engine must supply authenticated ciphertext and enforce
 * the user's opt-in. A local forwarding record is not a destination delivery receipt.
 */
internal class WeshRelayStore(
    context: Context,
    private val clock: () -> Long = System::currentTimeMillis,
    databaseName: String = "wesh.db"
) : Closeable {
    private val storage = WeshDatabase(context.applicationContext, databaseName)

    fun put(
        id: String, sender: String, recipient: String, expiresAt: Long,
        maxHops: Int, remainingHops: Int, encoded: ByteArray
    ): Boolean = storeEnvelope(
        id, sender, recipient, expiresAt, maxHops, remainingHops, encoded
    ) == RelayPutResult.STORED

    fun storeEnvelope(
        id: String, sender: String, recipient: String, expiresAt: Long,
        maxHops: Int, remainingHops: Int, encoded: ByteArray, copies: Int = 1
    ): RelayPutResult {
        val now = clock()
        if (!ID.matches(id) || !FINGERPRINT.matches(sender) || !FINGERPRINT.matches(recipient)
            || sender == recipient || expiresAt <= now || expiresAt - now > MAX_TTL_MS
            || maxHops !in 1..MAX_HOPS || remainingHops !in 0..maxHops
            || copies !in 0..MAX_COPIES || encoded.size !in 1..MAX_ENVELOPE_BYTES) {
            return RelayPutResult.REJECTED
        }
        // Take a defensive copy before verification, hashing and persistence.
        val frame = encoded.copyOf()
        val metadata = try {
            WeshRelayEnvelope.inspect(frame, now)
        } catch (_: Exception) {
            return RelayPutResult.REJECTED
        }
        if (metadata.id != id || metadata.sender != sender || metadata.recipient != recipient
            || metadata.expiresAt != expiresAt || metadata.maxHops != maxHops) {
            return RelayPutResult.REJECTED
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(frame)
        return write { db ->
            purge(db, now)
            val duplicate = db.rawQuery(
                "SELECT encoded_hash FROM relay_seen WHERE id = ?", arrayOf(id)
            ).use {
                if (!it.moveToFirst()) null
                else if (MessageDigest.isEqual(it.getBlob(0), digest)) RelayPutResult.DUPLICATE
                else RelayPutResult.REJECTED
            }
            if (duplicate != null) return@write duplicate

            val usage = usage(db)
            if (usage.queued >= MAX_QUEUED || usage.bytes + frame.size > MAX_QUEUE_BYTES
                || usage.seen >= MAX_SEEN) return@write RelayPutResult.REJECTED

            db.insertOrThrow("relay_seen", null, ContentValues().apply {
                put("id", id)
                put("sender", sender)
                put("recipient", recipient)
                put("expires_at_ms", expiresAt)
                put("max_hops", maxHops)
                put("encoded_hash", digest)
            })
            db.insertOrThrow("relay_envelopes", null, ContentValues().apply {
                put("id", id)
                put("remaining_hops", remainingHops)
                put("encoded", frame)
                put("created_at_ms", now)
                put("copies", copies)
            })
            RelayPutResult.STORED
        }
    }

    fun contains(id: String): Boolean {
        require(ID.matches(id))
        return write { db ->
            purge(db, clock())
            db.rawQuery("SELECT 1 FROM relay_seen WHERE id = ?", arrayOf(id)).use {
                it.moveToFirst()
            }
        }
    }

    fun get(id: String): RelayEntry? {
        require(ID.matches(id))
        return write { db ->
            purge(db, clock())
            readEntries(db, "WHERE e.id = ?", arrayOf(id)).singleOrNull()
        }
    }

    fun pending(recipient: String? = null): List<RelayEntry> {
        require(recipient == null || FINGERPRINT.matches(recipient))
        return write { db ->
            purge(db, clock())
            val where = if (recipient == null) "" else "WHERE s.recipient = ?"
            readEntries(db, where, recipient?.let { arrayOf(it) })
        }
    }

    fun pendingForPeer(peer: String): List<RelayEntry> {
        require(FINGERPRINT.matches(peer))
        return write { db ->
            purge(db, clock())
            readEntries(
                db,
                """WHERE e.remaining_hops > 0 AND s.sender <> ?
                    AND (s.recipient = ? OR e.copies > 0)
                    AND NOT EXISTS (
                        SELECT 1 FROM relay_forwarded f WHERE f.id = e.id AND f.peer = ?
                    )
                    AND (s.recipient = ? OR
                        (SELECT COUNT(*) FROM relay_forwarded f WHERE f.id = e.id) < $MAX_PEERS_PER_ENTRY)""",
                arrayOf(peer, peer, peer, peer)
            )
        }
    }

    /** HyperMesh 2.0: copies this phone keeps after spraying or handing off. */
    fun setCopies(id: String, copies: Int): Boolean {
        require(ID.matches(id) && copies in 0..MAX_COPIES)
        return write { db ->
            db.update("relay_envelopes", ContentValues().apply { put("copies", copies) }, "id = ?", arrayOf(id)) == 1
        }
    }

    /** Envelopes from [sender] this phone carries for other people. Feeds the per-sender quota. */
    fun heldFrom(sender: String): Int {
        require(FINGERPRINT.matches(sender))
        return write { db ->
            purge(db, clock())
            db.rawQuery(
                "SELECT COUNT(*) FROM relay_envelopes e JOIN relay_seen s ON s.id = e.id WHERE s.sender = ?",
                arrayOf(sender)
            ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        }
    }

    fun loadPredictability(): Map<String, Pair<Double, Long>> =
        storage.readableDatabase.rawQuery("SELECT peer, p, updated_ms FROM mesh_predictability", null).use { cursor ->
            buildMap { while (cursor.moveToNext()) put(cursor.getString(0), cursor.getDouble(1) to cursor.getLong(2)) }
        }

    fun savePredictability(table: Map<String, Pair<Double, Long>>) = write { db ->
        db.delete("mesh_predictability", null, null)
        table.forEach { (peer, value) ->
            val (p, updated) = value
            if (FINGERPRINT.matches(peer) && p > 0 && p <= 1 && updated >= 0) {
                db.insertOrThrow("mesh_predictability", null, ContentValues().apply {
                    put("peer", peer)
                    put("p", p)
                    put("updated_ms", updated)
                })
            }
        }
    }

    /**
     * Record a confirmed transfer of a copy to one relay peer. Other eligible peers still
     * see the original hop budget. The engine decrements the hop budget for each outgoing copy.
     */
    fun markForwarded(id: String, peer: String): Boolean {
        require(ID.matches(id) && FINGERPRINT.matches(peer))
        return write { db ->
            val now = clock()
            purge(db, now)
            val canForward = db.rawQuery(
                """SELECT 1 FROM relay_envelopes e JOIN relay_seen s ON s.id = e.id
                    WHERE e.id = ? AND e.remaining_hops > 0 AND s.sender <> ?
                    AND (s.recipient = ? OR
                        (SELECT COUNT(*) FROM relay_forwarded f WHERE f.id = e.id) < $MAX_PEERS_PER_ENTRY)""",
                arrayOf(id, peer, peer)
            ).use { it.moveToFirst() }
            if (!canForward) return@write false
            db.insertWithOnConflict("relay_forwarded", null, ContentValues().apply {
                put("id", id)
                put("peer", peer)
                put("forwarded_at_ms", now)
            }, SQLiteDatabase.CONFLICT_IGNORE) != -1L
        }
    }

    /**
     * Intermediaries that confirmed holding a copy of [id], not counting the recipient. Courier 2.0
     * shows these messages as in transit; only the recipient's receipt delivers them.
     */
    fun carriers(id: String): Int {
        require(ID.matches(id))
        return storage.readableDatabase.rawQuery(
            """SELECT COUNT(*) FROM relay_forwarded f JOIN relay_seen s ON s.id = f.id
                WHERE f.id = ? AND f.peer <> s.recipient""",
            arrayOf(id)
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
    }

    /** Keep a tombstone until signed expiry, even after removing the local payload. */
    fun remove(id: String): Boolean {
        require(ID.matches(id))
        return write { db ->
            purge(db, clock())
            db.delete("relay_envelopes", "id = ?", arrayOf(id)) == 1
        }
    }

    /** Clear payloads while retaining active deduplication tombstones. */
    fun clear(): Int = write { db ->
        purge(db, clock())
        db.delete("relay_envelopes", null, null)
    }

    fun purgeExpired(): Int = write { db -> purge(db, clock()) }

    fun stats(): RelayStats = write { db ->
        purge(db, clock())
        usage(db)
    }

    private fun readEntries(db: SQLiteDatabase, where: String, args: Array<String>?): List<RelayEntry> =
        db.rawQuery(
            """SELECT s.id, s.sender, s.recipient, s.expires_at_ms, s.max_hops,
                e.remaining_hops, e.encoded, e.created_at_ms, e.copies
                FROM relay_envelopes e JOIN relay_seen s ON s.id = e.id
                $where ORDER BY e.created_at_ms, e.id""", args
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(RelayEntry(
                        cursor.getString(0), cursor.getString(1), cursor.getString(2),
                        cursor.getLong(3), cursor.getInt(4), cursor.getInt(5),
                        cursor.getBlob(6), cursor.getLong(7), cursor.getInt(8)
                    ))
                }
            }
        }

    private fun purge(db: SQLiteDatabase, now: Long): Int =
        db.delete("relay_seen", "expires_at_ms <= ?", arrayOf(now.toString()))

    private fun usage(db: SQLiteDatabase): RelayStats = db.rawQuery(
        """SELECT COUNT(*), COALESCE(SUM(length(encoded)), 0),
            (SELECT COUNT(*) FROM relay_seen) FROM relay_envelopes""", null
    ).use {
        check(it.moveToFirst())
        RelayStats(it.getInt(0), it.getLong(1), it.getInt(2))
    }

    private fun <T> write(block: (SQLiteDatabase) -> T): T {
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

    companion object {
        const val MAX_QUEUED = 500
        const val MAX_QUEUE_BYTES = 5L * 1024 * 1024
        const val MAX_ENVELOPE_BYTES = 16 * 1024
        const val MAX_TTL_MS = 7L * 24 * 60 * 60 * 1000
        const val MAX_HOPS = 8
        const val MAX_SEEN = 1500
        const val MAX_PEERS_PER_ENTRY = 32
        const val MAX_COPIES = 16
        private val ID = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        private val FINGERPRINT = Regex("[0-9a-f]{64}")
    }
}
