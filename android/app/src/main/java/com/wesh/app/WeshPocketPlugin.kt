package com.wesh.app

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.result.ActivityResult
import androidx.core.content.FileProvider
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.ActivityCallback
import com.getcapacitor.annotation.CapacitorPlugin
import com.wesh.app.nexus.MediaLimits
import com.wesh.app.nexus.PocketCatalog
import com.wesh.app.nexus.PocketCategory
import com.wesh.app.nexus.PocketEntry
import com.wesh.app.nexus.PocketLicense
import com.wesh.app.nexus.PocketLimits
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors

/**
 * WESH Pocket: an offline library kept in the app's private storage. Files are copied in streams,
 * never whole into memory, and opened only when the person asks, with the app they pick.
 */
@CapacitorPlugin(name = "WeshPocket")
class WeshPocketPlugin : Plugin() {
    private class PocketException(message: String) : Exception(message)
    private class Row(val entry: PocketEntry, val mime: String, val origin: String, val addedAt: Long)

    private lateinit var store: ChatStore
    private lateinit var groups: ChatGroups
    private lateinit var swarm: ChatSwarm
    private lateinit var folder: File
    private val worker = Executors.newSingleThreadExecutor()
    private val idPattern = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

    override fun load() {
        store = ChatStore(context.applicationContext)
        groups = ChatGroups(store)
        swarm = ChatSwarm(context.applicationContext, store, groups)
        folder = File(context.filesDir, "pocket").apply { mkdirs() }
    }

    @PluginMethod
    fun list(call: PluginCall) = run(call) {
        val category = call.getString("category")?.takeIf(String::isNotEmpty)?.let { PocketCategory.of(it) ?: throw PocketException("Categoría desconocida.") }
        val rows = rows()
        val found = PocketCatalog.search(rows.map { it.entry }, call.getString("query").orEmpty(), category).map { it.id }.toSet()
        val byId = rows.associateBy { it.entry.id }
        JSObject()
            .put("items", JSArray().apply { found.forEach { id -> byId[id]?.let { put(json(it)) } } })
            .put("total", rows.size)
            .put("counts", JSObject().apply { PocketCategory.entries.forEach { c -> put(c.key, rows.count { it.entry.category == c }) } })
            .put("used", rows.sumOf { it.entry.size })
            .put("free", folder.usableSpace)
            .put("categories", JSArray().apply { PocketCategory.entries.forEach { put(JSObject().put("key", it.key).put("label", it.label)) } })
            .put("licenses", JSArray().apply { PocketLicense.entries.forEach {
                put(JSObject().put("key", it.key).put("label", it.label).put("shareable", it.shareable).put("note", it.note)) } })
    }

    /** Opens the file picker; the description the person typed comes in the same call. */
    @PluginMethod
    fun importFile(call: PluginCall) {
        try { describe(call, "archivo") } catch (error: PocketException) { return call.reject(error.message, "POCKET_INPUT") }
        catch (error: IllegalArgumentException) { return call.reject(error.message, "POCKET_INPUT") }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        startActivityForResult(call, intent, "filePicked")
    }

    @ActivityCallback
    fun filePicked(call: PluginCall, result: ActivityResult) {
        val uri = result.data?.data
        if (result.resultCode != Activity.RESULT_OK || uri == null) return call.resolve(JSObject().put("added", false))
        run(call) {
            val resolver = context.contentResolver
            var name = "archivo"
            var size = -1L
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst()) { name = it.getString(0) ?: name; if (!it.isNull(1)) size = it.getLong(1) }
            }
            if (size >= 0 && !PocketCatalog.fits(size, folder.usableSpace)) throw PocketException(spaceMessage(size))
            val mime = resolver.getType(uri)?.takeIf { MediaLimits.MIME.matches(it) } ?: "application/octet-stream"
            val stream = resolver.openInputStream(uri) ?: throw PocketException("No se pudo leer el archivo.")
            add(call, stream, name, mime, "import")
        }
    }

    /** Keeps a complete file from a group or zone in Pocket, with the details the person gives. */
    @PluginMethod
    fun fromGroup(call: PluginCall) = run(call) {
        val group = call.getString("group")?.takeIf(idPattern::matches) ?: throw PocketException("Falta el grupo.")
        val message = call.getString("messageId") ?: throw PocketException("Falta el mensaje.")
        val temp = File(folder, "${UUID.randomUUID()}.export")
        try {
            val (mime, name) = swarm.export(group, message, temp) ?: throw PocketException("El archivo todavía no está completo.")
            if (!PocketCatalog.fits(temp.length(), folder.usableSpace + temp.length())) throw PocketException(spaceMessage(temp.length()))
            add(call, temp.inputStream(), name, mime, "group")
        } finally { temp.delete() }
    }

    @PluginMethod
    fun update(call: PluginCall) = run(call) {
        val id = id(call)
        val row = rows().firstOrNull { it.entry.id == id } ?: throw PocketException("Ese elemento ya no está.")
        val (title, author, description, category, license) = describe(call, row.entry.fileName)
        store.write { db ->
            db.update("pocket_items", ContentValues().apply {
                put("title", title); put("author", author); put("description", description)
                put("category", category.key); put("license", license.key)
            }, "id = ?", arrayOf(id))
        }
        JSObject().put("ok", true)
    }

    @PluginMethod
    fun remove(call: PluginCall) = run(call) {
        val id = id(call)
        store.write { db -> db.delete("pocket_items", "id = ?", arrayOf(id)) }
        File(folder, id).delete()
        JSObject().put("ok", true)
    }

    /** Copies the item to a temporary file and lets the person pick the app that opens it. Nothing opens by itself. */
    @PluginMethod
    fun open(call: PluginCall) = run(call) {
        val row = rows().firstOrNull { it.entry.id == id(call) } ?: throw PocketException("Ese elemento ya no está.")
        val exports = File(File(context.cacheDir, "exports"), UUID.randomUUID().toString()).apply { mkdirs() }
        val target = File(exports, safeName(row.entry.fileName))
        File(folder, row.entry.id).inputStream().use { input -> target.outputStream().use { input.copyTo(it, 64 * 1024) } }
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", target)
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, row.mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        activity.runOnUiThread {
            runCatching { activity.startActivity(Intent.createChooser(intent, row.entry.title)) }
        }
        JSObject().put("ok", true)
    }

    /** Posts the item as a file in a zone or group (WESH Swarm), only if its licence allows it. */
    @PluginMethod
    fun shareToGroup(call: PluginCall) = run(call) {
        val row = rows().firstOrNull { it.entry.id == id(call) } ?: throw PocketException("Ese elemento ya no está.")
        PocketCatalog.canShare(row.entry)?.let { throw PocketException(it) }
        val group = call.getString("group")?.takeIf(idPattern::matches) ?: throw PocketException("Elige una zona.")
        // Swarm checks that the group exists and that this phone may post in it.
        val sent = File(folder, row.entry.id).inputStream().use { swarm.share(group, row.mime, row.entry.fileName, it) }
        WeshNexus.appEngine?.flush()
        WeshContinuousService.flush()
        JSObject().put("ok", true).put("unreachable", sent.unreachable.size)
    }

    private data class Details(val title: String, val author: String, val description: String, val category: PocketCategory, val license: PocketLicense)

    private fun describe(call: PluginCall, fileName: String): Details {
        val category = PocketCategory.of(call.getString("category")) ?: throw PocketException("Elige una categoría.")
        val license = PocketLicense.of(call.getString("license")) ?: throw PocketException("Elige la licencia. Si no la sabes, elige “No sé la licencia”.")
        val (title, author, description) = PocketCatalog.validate(call.getString("title"), fileName, call.getString("author"), call.getString("description"))
        return Details(title, author, description, category, license)
    }

    private fun add(call: PluginCall, input: InputStream, name: String, mime: String, origin: String): JSObject {
        if (rows().size >= PocketLimits.MAX_ITEMS) throw PocketException("Pocket admite hasta ${PocketLimits.MAX_ITEMS} elementos.")
        val details = describe(call, name)
        val id = UUID.randomUUID().toString()
        val part = File(folder, "$id.part")
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        try {
            input.use { source ->
                part.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = source.read(buffer)
                        if (n < 0) break
                        size += n
                        if (size > PocketLimits.MAX_SIZE) throw PocketException("Pocket guarda archivos de hasta 1 GB.")
                        if (size % (8L * 1024 * 1024) < n && folder.usableSpace < PocketLimits.RESERVE) throw PocketException(spaceMessage(size))
                        digest.update(buffer, 0, n)
                        out.write(buffer, 0, n)
                    }
                }
            }
            if (size == 0L) throw PocketException("El archivo está vacío.")
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            val existing = rows().firstOrNull { sha(it.entry.id) == hash }
            if (existing != null) throw PocketException("Ya está en Pocket como “${existing.entry.title}”.")
            if (!part.renameTo(File(folder, id))) throw PocketException("No se pudo guardar el archivo.")
            store.write { db ->
                db.insertOrThrow("pocket_items", null, ContentValues().apply {
                    put("id", id); put("title", details.title); put("category", details.category.key); put("license", details.license.key)
                    put("author", details.author); put("description", details.description); put("file_name", safeName(name))
                    put("mime", mime); put("size", size); put("sha256", hash); put("origin", origin); put("added_at_ms", System.currentTimeMillis())
                })
            }
            return JSObject().put("added", true).put("id", id)
        } catch (error: Exception) {
            File(folder, id).takeIf { it.exists() && rows().none { row -> row.entry.id == id } }?.delete()
            throw error
        } finally {
            part.delete()
        }
    }

    private fun sha(id: String): String? = store.storage.readableDatabase.rawQuery("SELECT sha256 FROM pocket_items WHERE id = ?", arrayOf(id))
        .use { if (it.moveToFirst()) it.getString(0) else null }

    private fun rows(): List<Row> = store.storage.readableDatabase.rawQuery(
        "SELECT id, title, category, license, author, description, file_name, size, mime, origin, added_at_ms FROM pocket_items ORDER BY added_at_ms DESC", null
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                val category = PocketCategory.of(cursor.getString(2)) ?: continue
                val license = PocketLicense.of(cursor.getString(3)) ?: continue
                add(Row(PocketEntry(cursor.getString(0), cursor.getString(1), category, license, cursor.getString(4), cursor.getString(5),
                    cursor.getString(6), cursor.getLong(7)), cursor.getString(8), cursor.getString(9), cursor.getLong(10)))
            }
        }
    }

    private fun json(row: Row) = JSObject().put("id", row.entry.id).put("title", row.entry.title)
        .put("category", row.entry.category.key).put("categoryLabel", row.entry.category.label)
        .put("license", row.entry.license.key).put("licenseLabel", row.entry.license.label).put("licenseNote", row.entry.license.note)
        .put("author", row.entry.author).put("description", row.entry.description).put("fileName", row.entry.fileName)
        .put("size", row.entry.size).put("origin", row.origin).put("addedAt", row.addedAt)
        .put("shareBlocked", PocketCatalog.canShare(row.entry))

    private fun id(call: PluginCall) = call.getString("id")?.takeIf(idPattern::matches) ?: throw PocketException("Elige un elemento.")
    private fun safeName(name: String) = name.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1f]"), "_").trim().take(200).ifEmpty { "archivo" }
    private fun spaceMessage(size: Long) = "No hay espacio suficiente. Pocket deja siempre 200 MB libres en el teléfono."

    private fun run(call: PluginCall, operation: () -> JSObject) {
        worker.execute {
            try { call.resolve(operation()) }
            catch (error: PocketException) { call.reject(error.message, "POCKET") }
            catch (error: IllegalArgumentException) { call.reject(error.message?.takeIf { it.length < 140 } ?: "Revisa los datos.", "POCKET_INPUT") }
            catch (_: Exception) { call.reject("No se pudo completar la operación en Pocket.", "POCKET_FAILED") }
        }
    }
}
