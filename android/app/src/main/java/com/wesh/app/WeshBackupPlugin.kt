package com.wesh.app

import android.app.Activity
import android.content.Intent
import androidx.activity.result.ActivityResult
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.ActivityCallback
import com.getcapacitor.annotation.CapacitorPlugin
import com.wesh.app.nexus.BackupFormat
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * WESH Everywhere: encrypted backups that the person saves and opens with the system file picker.
 * WESH never uploads them anywhere; where the file goes is the person's choice in the picker.
 */
@CapacitorPlugin(name = "WeshBackup")
class WeshBackupPlugin : Plugin() {
    private val worker = Executors.newSingleThreadExecutor()
    private var sealed: ByteArray? = null
    private var passphrase: CharArray? = null

    private fun forget() {
        sealed?.fill(0); sealed = null
        passphrase?.fill('\u0000'); passphrase = null
    }

    private fun phrase(call: PluginCall, checkStrength: Boolean): CharArray? {
        val text = call.getString("passphrase").orEmpty().toCharArray()
        if (checkStrength) BackupFormat.passphraseProblem(text)?.let { text.fill('\u0000'); call.reject(it.text, "BACKUP_PASSPHRASE"); return null }
        if (text.isEmpty()) { call.reject("Escribe la frase de la copia.", "BACKUP_PASSPHRASE"); return null }
        return text
    }

    /** What a backup would hold right now, so the person knows before choosing a passphrase. */
    @PluginMethod
    fun summary(call: PluginCall) {
        worker.execute {
            try {
                val content = ChatStore(context).use { ChatBackup(it).collect() }
                call.resolve(JSObject().put("contacts", content.contacts.size).put("messages", content.messages.size).put("notes", content.notes.size))
            } catch (error: Exception) {
                call.reject(error.message ?: "No se pudo leer lo que tienes en este teléfono.")
            }
        }
    }

    @PluginMethod
    fun create(call: PluginCall) {
        val secret = phrase(call, checkStrength = true) ?: return
        worker.execute {
            try {
                check(sealed == null) { "Ya hay una copia esperando a guardarse." }
                val plain = ChatStore(context).use { BackupPayload.encode(ChatBackup(it).collect()) }
                try { sealed = BackupFormat.seal(plain, secret) } finally { plain.fill(0) }
                val day = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date())
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, "WESH-copia-$day.weshbackup")
                activity.runOnUiThread { startActivityForResult(call, intent, "finishCreate") }
            } catch (error: Exception) {
                forget()
                call.reject(error.message ?: "No se pudo preparar la copia.")
            } finally {
                secret.fill('\u0000')
            }
        }
    }

    @ActivityCallback
    fun finishCreate(call: PluginCall, result: ActivityResult) {
        worker.execute {
            try {
                val uri = result.data?.data
                val bytes = sealed
                if (result.resultCode != Activity.RESULT_OK || uri == null || bytes == null) {
                    call.resolve(JSObject().put("saved", false)); return@execute
                }
                context.contentResolver.openOutputStream(uri, "w")!!.use { it.write(bytes) }
                call.resolve(JSObject().put("saved", true).put("bytes", bytes.size))
            } catch (_: Exception) {
                call.reject("No se pudo guardar el archivo.")
            } finally {
                forget()
            }
        }
    }

    @PluginMethod
    fun restore(call: PluginCall) {
        val secret = phrase(call, checkStrength = false) ?: return
        if (passphrase != null) { secret.fill('\u0000'); return call.reject("Ya estás abriendo una copia.") }
        passphrase = secret
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        startActivityForResult(call, intent, "finishRestore")
    }

    @ActivityCallback
    fun finishRestore(call: PluginCall, result: ActivityResult) {
        worker.execute {
            val secret = passphrase
            try {
                val uri = result.data?.data
                if (result.resultCode != Activity.RESULT_OK || uri == null || secret == null) {
                    call.resolve(JSObject().put("restored", false)); return@execute
                }
                val file = context.contentResolver.openInputStream(uri)!!.use { input ->
                    val out = ByteArrayOutputStream()
                    val chunk = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(chunk)
                        if (read < 0) break
                        if (out.size() + read > BackupFormat.MAX_FILE) throw BackupFormat.Refused(BackupFormat.Problem.TOO_BIG)
                        out.write(chunk, 0, read)
                    }
                    out.toByteArray()
                }
                val plain = BackupFormat.open(file, secret)
                val content = try { BackupPayload.decode(plain) } finally { plain.fill(0) }
                val done = ChatStore(context).use { ChatBackup(it).restore(content) }
                call.resolve(JSObject().put("restored", true).put("contacts", done.contacts)
                    .put("messages", done.messages).put("skipped", done.skipped).put("notes", done.notes))
            } catch (refused: BackupFormat.Refused) {
                call.reject(refused.problem.text, "BACKUP_" + refused.problem.name)
            } catch (error: IllegalArgumentException) {
                call.reject(error.message ?: "La copia no es válida.", "BACKUP_INVALID")
            } catch (_: Exception) {
                call.reject("No se pudo abrir la copia.")
            } finally {
                forget()
            }
        }
    }

    override fun handleOnDestroy() {
        forget()
        worker.shutdownNow()
    }
}
