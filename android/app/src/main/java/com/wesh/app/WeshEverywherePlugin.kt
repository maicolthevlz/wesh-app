package com.wesh.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import java.util.concurrent.Executors

/**
 * WESH Everywhere between the person's own devices: marking them, notes kept in step, and the
 * clipboard, which WESH reads or writes only when the person taps the button that says so.
 */
@CapacitorPlugin(name = "WeshEverywhere")
class WeshEverywherePlugin : Plugin() {
    private val worker = Executors.newSingleThreadExecutor()

    private fun run(call: PluginCall, block: (ChatEverywhere) -> JSObject) {
        worker.execute {
            try {
                val result = ChatStore(context).use { block(ChatEverywhere(it)) }
                call.resolve(result)
            } catch (refused: ChatEverywhere.Refused) {
                call.reject(refused.message, "EVERYWHERE_REFUSED")
            } catch (_: Exception) {
                call.reject("No se pudo completar.")
            }
        }
    }

    @PluginMethod
    fun state(call: PluginCall) = run(call) { everywhere ->
        val devices = JSArray()
        everywhere.devices().forEach {
            devices.put(JSObject().put("fingerprint", it.fingerprint).put("alias", it.alias).put("own", it.own).put("blocked", it.blocked))
        }
        val notes = JSArray()
        everywhere.notes().forEach {
            notes.put(JSObject().put("id", it.id).put("text", it.text).put("changedAtMs", it.changedAtMs))
        }
        JSObject().put("devices", devices).put("notes", notes)
    }

    @PluginMethod
    fun setOwn(call: PluginCall) {
        val fingerprint = call.getString("fingerprint").orEmpty()
        val own = call.getBoolean("own") ?: return call.reject("Falta la elección.")
        run(call) { everywhere ->
            val sent = everywhere.setOwn(fingerprint, own)
            if (sent > 0) ChatEverywhere.send()
            JSObject().put("sent", sent)
        }
    }

    @PluginMethod
    fun saveNote(call: PluginCall) {
        val id = call.getString("id")?.takeIf { it.isNotEmpty() }
        val text = call.getString("text").orEmpty()
        run(call) { everywhere ->
            val note = everywhere.save(id, text)
            ChatEverywhere.send()
            JSObject().put("id", note.id).put("changedAtMs", note.changedAtMs)
        }
    }

    @PluginMethod
    fun removeNote(call: PluginCall) {
        val id = call.getString("id").orEmpty()
        run(call) { everywhere -> everywhere.remove(id); ChatEverywhere.send(); JSObject().put("removed", true) }
    }

    /** Reads the clipboard once, now, because the person tapped "Enviar portapapeles", and sends it. */
    @PluginMethod
    fun sendClipboard(call: PluginCall) {
        val fingerprint = call.getString("fingerprint").orEmpty()
        activity.runOnUiThread {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = runCatching { clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString() }
                .getOrNull().orEmpty()
            if (text.isEmpty()) return@runOnUiThread call.reject("El portapapeles está vacío o Android no dejó leerlo.", "EVERYWHERE_REFUSED")
            run(call) { everywhere -> everywhere.sendClipboard(fingerprint, text); ChatEverywhere.send(); JSObject().put("sent", true) }
        }
    }

    /** Puts text in the clipboard because the person tapped "Copiar" on it. */
    @PluginMethod
    fun copy(call: PluginCall) {
        val text = call.getString("text").orEmpty()
        if (text.isEmpty() || text.length > 8000) return call.reject("No hay nada que copiar.")
        activity.runOnUiThread {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("WESH", text))
            call.resolve(JSObject().put("copied", true))
        }
    }

    override fun handleOnDestroy() {
        worker.shutdownNow()
    }
}
