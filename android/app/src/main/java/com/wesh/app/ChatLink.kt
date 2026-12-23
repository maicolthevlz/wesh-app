package com.wesh.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.wesh.app.nexus.LinkHttp
import com.wesh.app.nexus.LinkMessage
import com.wesh.app.nexus.LinkPolicy
import com.wesh.app.nexus.LinkText
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.nio.charset.Charset
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * WESH Link (WESH NEXT Block F): this phone's settings as a gateway, and the work of answering a
 * contact's request. See [LinkPolicy] for the rules. Nothing here runs until the owner turns it on.
 */
internal class ChatLink(private val store: ChatStore) {
    data class Settings(val enabled: Boolean, val dailyRequests: Int, val dailyBytes: Long, val unmeteredOnly: Boolean)
    data class Member(val fingerprint: String, val alias: String, val allowed: Boolean, val requests: Int, val bytes: Long)

    fun settings(): Settings = store.storage.readableDatabase.rawQuery(
        "SELECT enabled, daily_requests, daily_bytes, unmetered_only FROM link_gateway WHERE id = 1", null
    ).use { c ->
        if (c.moveToFirst()) Settings(c.getInt(0) == 1, c.getInt(1), c.getLong(2), c.getInt(3) == 1)
        else Settings(false, LinkPolicy.DEFAULT_DAILY_REQUESTS, LinkPolicy.DEFAULT_DAILY_BYTES, true)
    }

    fun saveSettings(settings: Settings) {
        require(settings.dailyRequests in LinkPolicy.DAILY_REQUEST_CHOICES) { "Cantidad de pedidos no válida." }
        require(settings.dailyBytes in LinkPolicy.DAILY_BYTE_CHOICES) { "Límite diario no válido." }
        require(!settings.enabled || sites().isNotEmpty()) { "Agrega al menos un sitio antes de activar WESH Link." }
        store.write { db ->
            db.insertWithOnConflict("link_gateway", null, ContentValues().apply {
                put("id", 1)
                put("enabled", if (settings.enabled) 1 else 0)
                put("daily_requests", settings.dailyRequests)
                put("daily_bytes", settings.dailyBytes)
                put("unmetered_only", if (settings.unmeteredOnly) 1 else 0)
                put("updated_at_ms", System.currentTimeMillis())
            }, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    fun sites(): List<String> = store.storage.readableDatabase.rawQuery("SELECT host FROM link_sites ORDER BY host", null)
        .use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

    fun addSite(text: String): String {
        val host = LinkPolicy.normalizeHost(text.trim().removePrefix("https://").removePrefix("http://").substringBefore('/'))
            ?: throw IllegalArgumentException("Escribe un nombre de sitio, como wikipedia.org.")
        store.write { db ->
            val count = db.rawQuery("SELECT COUNT(*) FROM link_sites", null).use { it.moveToFirst(); it.getInt(0) }
            check(count < LinkPolicy.MAX_HOSTS) { "Puedes permitir hasta ${LinkPolicy.MAX_HOSTS} sitios." }
            db.insertWithOnConflict("link_sites", null, ContentValues().apply {
                put("host", host)
                put("added_at_ms", System.currentTimeMillis())
            }, SQLiteDatabase.CONFLICT_IGNORE)
        }
        return host
    }

    fun removeSite(host: String) {
        store.write { db ->
            db.delete("link_sites", "host = ?", arrayOf(host))
            // Without sites there is nothing to offer, so Link turns itself off.
            if (db.rawQuery("SELECT COUNT(*) FROM link_sites", null).use { it.moveToFirst(); it.getInt(0) } == 0)
                db.execSQL("UPDATE link_gateway SET enabled = 0")
        }
    }

    fun members(): List<Member> {
        val db = store.storage.readableDatabase
        val allowed = db.rawQuery("SELECT conversation_id FROM chat_preferences WHERE link_at_ms IS NOT NULL", null)
            .use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }
        val today = LinkPolicy.day(System.currentTimeMillis())
        val used = db.rawQuery("SELECT conversation_id, requests, bytes FROM link_usage WHERE day = ?", arrayOf(today.toString()))
            .use { c -> buildMap { while (c.moveToNext()) put(c.getString(0), c.getInt(1) to c.getLong(2)) } }
        return store.contacts().filter { !it.blocked }.map {
            val usage = used[it.fingerprint]
            Member(it.fingerprint, it.alias, it.fingerprint in allowed, usage?.first ?: 0, usage?.second ?: 0)
        }
    }

    fun setAllowed(peer: String, allowed: Boolean) {
        store.write { db ->
            val chat = store.conversation(db, peer)
            db.insertWithOnConflict("chat_preferences", null, ContentValues().apply { put("conversation_id", chat) },
                SQLiteDatabase.CONFLICT_IGNORE)
            db.update("chat_preferences", ContentValues().apply {
                if (allowed) put("link_at_ms", System.currentTimeMillis()) else putNull("link_at_ms")
            }, "conversation_id = ?", arrayOf(chat))
        }
    }

    private fun allowed(db: SQLiteDatabase, peer: String): Boolean = db.rawQuery(
        "SELECT 1 FROM chat_preferences p JOIN contacts c ON c.fingerprint = p.conversation_id " +
            "WHERE p.conversation_id = ? AND p.link_at_ms IS NOT NULL AND c.blocked_at_ms IS NULL AND c.verified_at_ms IS NOT NULL", arrayOf(peer)
    ).use { it.moveToFirst() }

    /**
     * Counts a request against today's quota before any work, so a flood costs the sender and not
     * this phone. Returns the refusal, or null when the request may go ahead.
     */
    fun admit(peer: String, now: Long = System.currentTimeMillis()): LinkPolicy.Refusal? = store.write { db ->
        val settings = settings()
        if (!settings.enabled || !allowed(db, peer)) return@write LinkPolicy.Refusal.OFF
        val today = LinkPolicy.day(now)
        db.delete("link_usage", "day < ?", arrayOf(today.toString()))
        val usage = db.rawQuery("SELECT requests, bytes FROM link_usage WHERE conversation_id = ? AND day = ?",
            arrayOf(peer, today.toString())).use { c ->
            if (c.moveToFirst()) LinkPolicy.Usage(c.getInt(0), c.getLong(1)) else LinkPolicy.Usage(0, 0)
        }
        if (!LinkPolicy.withinQuota(usage, LinkPolicy.Quota(settings.dailyRequests, settings.dailyBytes))) return@write LinkPolicy.Refusal.QUOTA
        db.execSQL("INSERT INTO link_usage (conversation_id, day, requests, bytes) VALUES (?, ?, 1, 0) " +
            "ON CONFLICT (conversation_id, day) DO UPDATE SET requests = requests + 1", arrayOf<Any>(peer, today))
        null
    }

    fun charge(peer: String, bytes: Long, now: Long = System.currentTimeMillis()) {
        store.write { db ->
            db.execSQL("UPDATE link_usage SET bytes = bytes + ? WHERE conversation_id = ? AND day = ?",
                arrayOf<Any>(bytes, peer, LinkPolicy.day(now)))
        }
    }

    /** Remaining text bytes this contact may receive today. */
    fun remainingBytes(peer: String, now: Long = System.currentTimeMillis()): Long {
        val used = store.storage.readableDatabase.rawQuery("SELECT bytes FROM link_usage WHERE conversation_id = ? AND day = ?",
            arrayOf(peer, LinkPolicy.day(now).toString())).use { if (it.moveToFirst()) it.getLong(0) else 0L }
        return (settings().dailyBytes - used).coerceAtLeast(0)
    }

    data class Page(val target: LinkPolicy.Target, val status: Int, val text: String)

    /**
     * Fetches one page. Every hop is checked again: an allowed site, a public address that is used
     * for the connection itself (so a second DNS answer cannot point elsewhere), and the certificate
     * for that name. Only text comes back.
     */
    fun fetch(first: LinkPolicy.Target, sites: List<String>): Page {
        var target = first
        repeat(LinkPolicy.MAX_REDIRECTS + 1) {
            if (!LinkPolicy.hostAllowed(target.host, sites)) throw LinkPolicy.Refused(LinkPolicy.Refusal.SITE)
            val addresses = runCatching { InetAddress.getAllByName(target.host).take(4) }.getOrNull()
                ?: throw LinkPolicy.Refused(LinkPolicy.Refusal.NETWORK)
            if (addresses.isEmpty() || addresses.any { !LinkPolicy.publicAddress(it.address) }) throw LinkPolicy.Refused(LinkPolicy.Refusal.ADDRESS)
            // Every address was checked above; the first one that answers is used.
            var failure: LinkPolicy.Refused? = null
            val response = addresses.firstNotNullOfOrNull { address ->
                try { get(target, address) } catch (refused: LinkPolicy.Refused) {
                    if (refused.reason != LinkPolicy.Refusal.NETWORK) throw refused
                    failure = refused
                    null
                }
            } ?: throw failure ?: LinkPolicy.Refused(LinkPolicy.Refusal.NETWORK)
            if (response.status in setOf(301, 302, 303, 307, 308)) {
                val location = response.headers["location"] ?: throw LinkPolicy.Refused(LinkPolicy.Refusal.NETWORK)
                val next = runCatching { URI(target.url).resolve(location.trim()).toString() }.getOrNull()
                target = next?.let(LinkPolicy::target) ?: throw LinkPolicy.Refused(LinkPolicy.Refusal.BAD_URL)
                return@repeat
            }
            val type = LinkPolicy.mediaType(response.headers["content-type"])
            if (response.body.isNotEmpty() && type !in LinkPolicy.TEXT_TYPES) throw LinkPolicy.Refused(LinkPolicy.Refusal.TYPE)
            val charset = LinkPolicy.charset(response.headers["content-type"])
                ?.let { runCatching { Charset.forName(it) }.getOrNull() } ?: Charsets.UTF_8
            val raw = String(response.body, charset)
            val text = if (type == "text/html" || type == "application/xhtml+xml") LinkText.fromHtml(raw) else LinkText.tidy(raw)
            return Page(target, response.status, LinkText.cut(text))
        }
        throw LinkPolicy.Refused(LinkPolicy.Refusal.REDIRECTS)
    }

    private fun get(target: LinkPolicy.Target, address: InetAddress): LinkHttp.Response {
        val raw = Socket()
        val watchdog = Thread { runCatching { Thread.sleep(TOTAL_MS); raw.close() } }.apply { isDaemon = true }
        try {
            raw.connect(InetSocketAddress(address, 443), CONNECT_MS)
            watchdog.start()
            // The host name passed here is what TLS uses for SNI and what the certificate must match.
            val socket = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, target.host, 443, true) as SSLSocket
            socket.use {
                it.soTimeout = READ_MS
                it.startHandshake()
                if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(target.host, it.session)) throw IOException("Certificate does not match")
                it.outputStream.apply { write(LinkHttp.request(target)); flush() }
                return LinkHttp.read(it.inputStream.buffered())
            }
        } catch (refused: LinkPolicy.Refused) {
            throw refused
        } catch (_: IOException) {
            throw LinkPolicy.Refused(LinkPolicy.Refusal.NETWORK)
        } finally {
            watchdog.interrupt()
            runCatching { raw.close() }
        }
    }

    companion object {
        private const val CONNECT_MS = 10_000
        private const val READ_MS = 15_000
        private const val TOTAL_MS = 30_000L

        // One page at a time for the whole app, with a short line; anything beyond waits its turn or is refused.
        private val worker = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(8)).apply { allowCoreThreadTimeOut(true) }

        private fun online(context: Context, unmeteredOnly: Boolean): Boolean {
            val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
            val caps = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
            return !unmeteredOnly || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        }

        /**
         * Called for every new message from a contact. A Link request is answered in the background
         * with a short message and, when it worked, the page as a text file.
         */
        fun onIncoming(context: Context, store: ChatStore, media: ChatMedia, peer: String, body: String) {
            val request = LinkMessage.parse(body) as? LinkMessage.Request ?: return
            val app = context.applicationContext
            val submitted = runCatching {
                worker.execute { runCatching { answer(app, store, media, peer, request.target) } }
            }
            if (submitted.isFailure) runCatching { reply(store, peer, LinkMessage.refused(request.target.url, LinkPolicy.Refusal.QUOTA)) }
        }

        private fun answer(context: Context, store: ChatStore, media: ChatMedia, peer: String, target: LinkPolicy.Target) {
            val link = ChatLink(store)
            val refusal = link.admit(peer) ?: if (!online(context, link.settings().unmeteredOnly)) {
                if (online(context, false)) LinkPolicy.Refusal.METERED else LinkPolicy.Refusal.NETWORK
            } else null
            if (refusal != null) return reply(store, peer, LinkMessage.refused(target.url, refusal))
            val page = try {
                link.fetch(target, link.sites())
            } catch (refused: LinkPolicy.Refused) {
                return reply(store, peer, LinkMessage.refused(target.url, refused.reason))
            }
            val bytes = page.text.toByteArray(Charsets.UTF_8)
            if (bytes.size > link.remainingBytes(peer)) return reply(store, peer, LinkMessage.refused(target.url, LinkPolicy.Refusal.QUOTA))
            store.queue(peer, LinkMessage.answer(page.target, page.status, bytes.size))
            if (bytes.isNotEmpty()) media.queue(peer, "text/plain", page.target.host + ".txt", ByteArrayInputStream(bytes))
            link.charge(peer, bytes.size.toLong())
            send()
        }

        private fun reply(store: ChatStore, peer: String, text: String) {
            store.queue(peer, text)
            send()
        }

        private fun send() {
            WeshNexus.appEngine?.flush()
            WeshContinuousService.flush()
        }
    }
}
