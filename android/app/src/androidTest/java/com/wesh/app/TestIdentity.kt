package com.wesh.app

import android.content.ContentValues
import java.security.MessageDigest

/** Fingerprint of a test public key, as ChatStore.trust computes it. */
internal fun testFingerprint(publicKey: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(publicKey).joinToString("") { "%02x".format(it.toInt() and 0xff) }

/** Gives a test database its own identity row, like the profile does on a real phone. */
internal fun ChatStore.seedIdentity(publicKey: ByteArray, name: String) = write { db ->
    db.insertOrThrow("local_identity", null, ContentValues().apply {
        put("singleton", 1)
        put("fingerprint", testFingerprint(publicKey))
        put("public_key", publicKey)
        put("keystore_alias", "test-$name")
        put("display_name", name)
        put("created_at_ms", 1L)
    })
}
