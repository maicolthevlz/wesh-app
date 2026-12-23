package com.wesh.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.wesh.app.nexus.PresenceBeacon
import java.io.Closeable

/**
 * Presence secrets for WESH Presence 1 (migration 005).
 *
 * The local secret is created once and handed only to verified contacts over a pinned wesh/2
 * session. Contact secrets let Nexus recognise a contact's rotating beacon. Rows follow the
 * contact and disappear with it. App backups stay disabled, as for the rest of this schema.
 */
internal class WeshPresenceStore(context: Context) : Closeable {
    private val storage = WeshDatabase(context.applicationContext)
    private val fingerprintPattern = Regex("[0-9a-f]{64}")

    @Synchronized
    fun localSecret(): ByteArray {
        val db = storage.writableDatabase
        db.rawQuery("SELECT secret FROM local_presence WHERE singleton = 1", null).use {
            if (it.moveToFirst()) return it.getBlob(0)
        }
        val secret = PresenceBeacon.newSecret()
        db.insertWithOnConflict("local_presence", null, ContentValues().apply {
            put("singleton", 1)
            put("secret", secret)
            put("created_at_ms", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_IGNORE)
        return db.rawQuery("SELECT secret FROM local_presence WHERE singleton = 1", null).use {
            check(it.moveToFirst())
            it.getBlob(0)
        }
    }

    /** Only stored for an existing, unblocked contact. Returns whether it was stored. */
    fun remember(fingerprint: String, secret: ByteArray): Boolean {
        require(fingerprintPattern.matches(fingerprint) && secret.size == PresenceBeacon.SECRET_BYTES)
        val db = storage.writableDatabase
        val known = db.rawQuery(
            "SELECT 1 FROM contacts WHERE fingerprint = ? AND blocked_at_ms IS NULL", arrayOf(fingerprint)
        ).use { it.moveToFirst() }
        if (!known) return false
        db.insertWithOnConflict("contact_presence", null, ContentValues().apply {
            put("fingerprint", fingerprint)
            put("secret", secret)
            put("received_at_ms", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_REPLACE)
        return true
    }

    fun contactSecrets(): Map<String, ByteArray> = storage.readableDatabase.rawQuery(
        """SELECT p.fingerprint, p.secret FROM contact_presence p
           JOIN contacts c ON c.fingerprint = p.fingerprint WHERE c.blocked_at_ms IS NULL""", null
    ).use { cursor ->
        buildMap { while (cursor.moveToNext()) put(cursor.getString(0), cursor.getBlob(1)) }
    }

    override fun close() = storage.close()
}
