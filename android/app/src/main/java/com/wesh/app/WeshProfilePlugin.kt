package com.wesh.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec

@CapacitorPlugin(name = "WeshProfile")
class WeshProfilePlugin : Plugin() {
    private lateinit var storage: WeshDatabase
    private val keystoreAlias = "wesh.identity.signing.v1"

    override fun load() {
        storage = WeshDatabase(context.applicationContext)
    }

    @PluginMethod
    fun getProfile(call: PluginCall) = withProfile(call, null)

    @PluginMethod
    fun setAlias(call: PluginCall) {
        val alias = call.getString("alias")?.trim()
        if (alias.isNullOrEmpty() || alias.length > 18 || alias.any { it < ' ' || it == '\u007f' }) {
            call.reject("Introduce un alias de 1 a 18 caracteres visibles.", "INVALID_ALIAS")
            return
        }
        withProfile(call, alias)
    }

    @Synchronized
    private fun withProfile(call: PluginCall, alias: String?) {
        try {
            val db = storage.writableDatabase
            val result: JSObject
            db.beginTransaction()
            try {
                val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                val savedKey = db.rawQuery(
                    "SELECT public_key FROM local_identity WHERE singleton = 1", null
                ).use { if (it.moveToFirst()) it.getBlob(0) else null }

                val installedKey = keyStore.getCertificate(keystoreAlias)?.publicKey?.encoded
                if (savedKey != null) {
                    check(installedKey != null && savedKey.contentEquals(installedKey)) {
                        "La clave local no coincide con la identidad guardada."
                    }
                } else {
                    val publicKey = installedKey ?: generatePublicKey()
                    val bytes = MessageDigest.getInstance("SHA-256").digest(publicKey)
                    val fingerprint = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
                    db.insertOrThrow("local_identity", null, ContentValues().apply {
                        put("singleton", 1)
                        put("display_name", alias ?: "Sin alias")
                        put("public_key", publicKey)
                        put("fingerprint", fingerprint)
                        put("keystore_alias", keystoreAlias)
                        put("created_at_ms", System.currentTimeMillis())
                    })
                }
                if (savedKey != null && alias != null) {
                    val values = ContentValues().apply { put("display_name", alias) }
                    db.update("local_identity", values, "singleton = 1", null)
                }
                result = db.rawQuery(
                    "SELECT display_name, fingerprint FROM local_identity WHERE singleton = 1", null
                ).use {
                    check(it.moveToFirst())
                    JSObject().put("alias", it.getString(0)).put("fingerprint", it.getString(1))
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            call.resolve(result)
        } catch (error: Exception) {
            call.reject("No se pudo abrir o guardar la identidad local.", "PROFILE_STORAGE", error)
        }
    }

    private fun generatePublicKey(): ByteArray {
        val algorithm = KeyProperties.KEY_ALGORITHM_EC
        val config = KeyGenParameterSpec.Builder(keystoreAlias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .build()
        return KeyPairGenerator.getInstance(algorithm, "AndroidKeyStore").run {
            initialize(config)
            generateKeyPair().public.encoded
        }
    }

    @Synchronized
    override fun handleOnDestroy() {
        if (::storage.isInitialized) storage.close()
        super.handleOnDestroy()
    }
}

internal class WeshDatabase(private val context: Context, databaseName: String = "wesh.db") :
    SQLiteOpenHelper(context, databaseName, null, 19) {
    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        applyMigration(db, "001_core.sql")
        applyMigration(db, "002_chat_storage.sql")
        applyMigration(db, "003_private_zones.sql")
        applyMigration(db, "004_relay_storage.sql")
        applyMigration(db, "005_nexus_presence.sql")
        applyMigration(db, "006_mesh_routing.sql")
        applyMigration(db, "007_media.sql")
        applyMigration(db, "008_groups.sql")
        applyMigration(db, "009_content.sql")
        applyMigration(db, "010_chat_library.sql")
        applyMigration(db, "011_swarm.sql")
        applyMigration(db, "012_zones.sql")
        applyMigration(db, "013_pocket.sql")
        applyMigration(db, "014_safe.sql")
        applyMigration(db, "015_link.sql")
        applyMigration(db, "016_everywhere.sql")
        applyMigration(db, "017_media_once.sql")
        applyMigration(db, "018_content_played.sql")
        applyMigration(db, "019_zone_history.sql")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        require(oldVersion in 1..18 && newVersion == 19)
        if (oldVersion == 1) applyMigration(db, "002_chat_storage.sql")
        if (oldVersion <= 2) applyMigration(db, "003_private_zones.sql")
        if (oldVersion == 1) ChatCipher.migrateLegacyRows(db)
        if (oldVersion <= 3) applyMigration(db, "004_relay_storage.sql")
        if (oldVersion <= 4) applyMigration(db, "005_nexus_presence.sql")
        if (oldVersion <= 5) applyMigration(db, "006_mesh_routing.sql")
        if (oldVersion <= 6) applyMigration(db, "007_media.sql")
        if (oldVersion <= 7) applyMigration(db, "008_groups.sql")
        if (oldVersion <= 8) applyMigration(db, "009_content.sql")
        if (oldVersion <= 9) applyMigration(db, "010_chat_library.sql")
        if (oldVersion <= 10) applyMigration(db, "011_swarm.sql")
        if (oldVersion <= 11) applyMigration(db, "012_zones.sql")
        if (oldVersion <= 12) applyMigration(db, "013_pocket.sql")
        if (oldVersion <= 13) applyMigration(db, "014_safe.sql")
        if (oldVersion <= 14) applyMigration(db, "015_link.sql")
        if (oldVersion <= 15) applyMigration(db, "016_everywhere.sql")
        if (oldVersion <= 16) applyMigration(db, "017_media_once.sql")
        if (oldVersion <= 17) applyMigration(db, "018_content_played.sql")
        applyMigration(db, "019_zone_history.sql")
    }

    private fun applyMigration(db: SQLiteDatabase, name: String) {
        val migration = context.assets.open("migrations/$name")
            .bufferedReader().use { it.readText() }
        migration.split(';').map(String::trim).filter(String::isNotEmpty).forEach(db::execSQL)
    }
}
