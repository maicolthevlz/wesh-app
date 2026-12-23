package com.wesh.app.nexus

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * WESH Universal Access (WESH NEXT Block E, spec §14): a small web portal that people without
 * WESH open from the host phone's local-only hotspot. It is plain HTTP on a local network: it is
 * NOT a WESH private session. Guests never get keys, never reach the host's contacts or chats, and
 * only see what the host chose to put in this room. Everything here is in memory and ends with
 * the room.
 */
object GuestLimits {
    const val MAX_GUESTS = 40
    const val MAX_LINE = 2048
    const val MAX_HEADERS = 40
    const val MAX_HEADER_BYTES = 8192
    const val MAX_BODY = 16 * 1024
    const val MAX_NAME = 40
    const val MAX_TEXT = 500
    const val MAX_MESSAGES = 200
    const val MAX_ANNOUNCEMENTS = 20
    const val MAX_POLLS = 10
    const val MAX_OPTIONS = 12
    const val MAX_FORMS = 5
    const val MAX_QUESTIONS = 10
    const val MAX_FILES = 30
    const val IDLE_MS = 2 * 60 * 60 * 1000L
    const val MAX_ROOM_MS = 12 * 60 * 60 * 1000L
    const val JOIN_ATTEMPTS = 5
    const val JOIN_WINDOW_MS = 60_000L
    const val JOIN_LOCK_FAILURES = 15
    const val REQUESTS = 60
    const val REQUEST_WINDOW_MS = 10_000L
    const val MESSAGE_GAP_MS = 1_000L
}

class HttpError(val status: Int, message: String) : Exception(message)

class HttpRequest(
    val method: String,
    val path: String,
    val query: Map<String, String>,
    val headers: Map<String, String>,
    val body: ByteArray
) {
    fun header(name: String) = headers[name.lowercase()]
    fun form(): Map<String, String> = HttpCodec.parseForm(String(body, UTF_8))
    fun cookie(name: String): String? = header("cookie")?.split(';')?.map(String::trim)
        ?.firstOrNull { it.startsWith("$name=") }?.substringAfter('=')
}

class HttpResponse(
    val status: Int,
    val type: String = "application/json; charset=utf-8",
    val body: ByteArray = ByteArray(0),
    val headers: List<Pair<String, String>> = emptyList(),
    /** Set for a host file, streamed by the server instead of read into memory (spec §11). */
    val file: String? = null,
    val upgrade: Boolean = false
) {
    companion object {
        fun json(status: Int, json: String, headers: List<Pair<String, String>> = emptyList()) =
            HttpResponse(status, body = json.toByteArray(UTF_8), headers = headers)
        fun error(status: Int, message: String) = json(status, """{"error":${Json.str(message)}}""")
    }
}

object HttpCodec {
    private val methods = setOf("GET", "POST")
    private val reasons = mapOf(200 to "OK", 204 to "No Content", 400 to "Bad Request", 401 to "Unauthorized",
        403 to "Forbidden", 404 to "Not Found", 405 to "Method Not Allowed", 409 to "Conflict", 410 to "Gone",
        413 to "Payload Too Large", 421 to "Misdirected Request", 429 to "Too Many Requests", 431 to "Request Header Fields Too Large",
        101 to "Switching Protocols", 500 to "Internal Server Error", 503 to "Service Unavailable")

    /** Every portal response carries these: nothing runs from another origin, nothing is cached or framed. */
    val securityHeaders = listOf(
        "Content-Security-Policy" to "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'",
        "X-Content-Type-Options" to "nosniff",
        "X-Frame-Options" to "DENY",
        "Referrer-Policy" to "no-referrer",
        "Cache-Control" to "no-store",
        "Cross-Origin-Opener-Policy" to "same-origin",
        "Cross-Origin-Resource-Policy" to "same-origin"
    )

    fun read(input: InputStream): HttpRequest {
        val line = line(input, GuestLimits.MAX_LINE, 414) ?: throw HttpError(400, "empty")
        val parts = line.split(' ')
        if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) throw HttpError(400, "request line")
        if (parts[0] !in methods) throw HttpError(405, "method")
        val target = parts[1]
        if (!target.startsWith("/") || target.length > 1024) throw HttpError(400, "target")
        val headers = HashMap<String, String>()
        var total = 0
        while (true) {
            val header = line(input, GuestLimits.MAX_HEADER_BYTES, 431) ?: throw HttpError(400, "headers")
            if (header.isEmpty()) break
            total += header.length
            if (total > GuestLimits.MAX_HEADER_BYTES || headers.size >= GuestLimits.MAX_HEADERS) throw HttpError(431, "headers")
            val colon = header.indexOf(':')
            if (colon <= 0 || header[0] == ' ' || header[0] == '\t') throw HttpError(400, "header")
            val name = header.substring(0, colon).trim().lowercase()
            if (name in headers && name in setOf("host", "content-length", "transfer-encoding")) throw HttpError(400, "duplicate")
            headers[name] = header.substring(colon + 1).trim()
        }
        if (headers["transfer-encoding"] != null) throw HttpError(400, "chunked bodies are not accepted")
        val length = headers["content-length"]?.let { it.toIntOrNull() ?: throw HttpError(400, "length") } ?: 0
        if (length < 0) throw HttpError(400, "length")
        if (length > GuestLimits.MAX_BODY) throw HttpError(413, "body")
        if (parts[0] == "GET" && length != 0) throw HttpError(400, "body on GET")
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(body, read, length - read)
            if (n < 0) throw HttpError(400, "short body")
            read += n
        }
        val path = target.substringBefore('?')
        if (path.contains("..") || path.contains('\\') || path.contains('%')) throw HttpError(400, "path")
        return HttpRequest(parts[0], path, parseForm(target.substringAfter('?', "")), headers, body)
    }

    /** One CRLF (or LF) terminated ISO-8859-1 line, or null at end of stream before any byte. */
    private fun line(input: InputStream, limit: Int, status: Int): String? {
        val out = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (out.isEmpty()) null else throw HttpError(400, "eof")
            if (b == '\n'.code) return out.toString().removeSuffix("\r")
            if (b == 0) throw HttpError(400, "nul")
            out.append(b.toChar())
            if (out.length > limit) throw HttpError(status, "too long")
        }
    }

    fun parseForm(text: String): Map<String, String> {
        if (text.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in text.split('&')) {
            if (pair.isEmpty() || out.size >= 64) continue
            val key = decode(pair.substringBefore('='))
            if (key !in out) out[key] = decode(pair.substringAfter('=', ""))
        }
        return out
    }

    private fun decode(text: String) = try { URLDecoder.decode(text, "UTF-8") } catch (_: IllegalArgumentException) { throw HttpError(400, "encoding") }

    fun head(status: Int, type: String?, length: Long?, extra: List<Pair<String, String>>): ByteArray {
        val out = StringBuilder("HTTP/1.1 $status ${reasons[status] ?: "Error"}\r\n")
        for ((name, value) in securityHeaders + extra) {
            require(name.none { it == '\r' || it == '\n' } && value.none { it == '\r' || it == '\n' }) { "header injection" }
            out.append(name).append(": ").append(value).append("\r\n")
        }
        if (type != null) out.append("Content-Type: ").append(type).append("\r\n")
        if (length != null) out.append("Content-Length: ").append(length).append("\r\n")
        if (status != 101) out.append("Connection: close\r\n")
        return out.append("\r\n").toString().toByteArray(Charsets.ISO_8859_1)
    }

    fun write(output: OutputStream, response: HttpResponse) {
        output.write(head(response.status, response.type, response.body.size.toLong(), response.headers))
        output.write(response.body)
        output.flush()
    }
}

/** RFC 6455, server side, used only to push "something changed" to guests' pages. */
object GuestSocket {
    private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

    fun accept(key: String): String {
        val raw = try { Base64.getDecoder().decode(key) } catch (_: IllegalArgumentException) { throw HttpError(400, "key") }
        if (raw.size != 16) throw HttpError(400, "key")
        return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + GUID).toByteArray(Charsets.ISO_8859_1)))
    }

    fun text(text: String): ByteArray = frame(0x1, text.toByteArray(UTF_8))
    fun close(): ByteArray = frame(0x8, ByteArray(0))
    fun pong(payload: ByteArray): ByteArray = frame(0xA, payload)

    private fun frame(opcode: Int, payload: ByteArray): ByteArray {
        require(payload.size <= 125 || opcode == 0x1 && payload.size <= 65535)
        val out = ByteArrayOutputStream()
        out.write(0x80 or opcode)
        if (payload.size <= 125) out.write(payload.size) else { out.write(126); out.write(payload.size shr 8); out.write(payload.size and 0xff) }
        out.write(payload)
        return out.toByteArray()
    }

    class Frame(val opcode: Int, val payload: ByteArray)

    /** Reads one client frame. Clients must mask; anything large is refused, since guests only send pings and close. */
    fun read(input: InputStream): Frame? {
        val b0 = input.read(); if (b0 < 0) return null
        val b1 = input.read(); if (b1 < 0) return null
        if (b1 and 0x80 == 0) throw HttpError(400, "unmasked")
        if (b0 and 0x80 == 0) throw HttpError(400, "fragmented")
        val length = b1 and 0x7f
        if (length > 125) throw HttpError(413, "frame")
        val mask = ByteArray(4).also { fill(input, it) }
        val payload = ByteArray(length).also { fill(input, it) }
        for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        return Frame(b0 and 0x0f, payload)
    }

    private fun fill(input: InputStream, into: ByteArray) {
        var read = 0
        while (read < into.size) { val n = input.read(into, read, into.size - read); if (n < 0) throw HttpError(400, "eof"); read += n }
    }
}

/** A minimal JSON writer: the portal only ever writes JSON, it never parses it. */
object Json {
    fun str(value: String?): String {
        if (value == null) return "null"
        val out = StringBuilder("\"")
        for (c in value) when {
            c == '"' -> out.append("\\\"")
            c == '\\' -> out.append("\\\\")
            c == '<' -> out.append("\\u003c")
            c == '>' -> out.append("\\u003e")
            c == '&' -> out.append("\\u0026")
            c == ' ' || c == ' ' || c < ' ' -> out.append("\\u%04x".format(c.code))
            else -> out.append(c)
        }
        return out.append('"').toString()
    }
    fun arr(items: Iterable<String>) = items.joinToString(",", "[", "]")
    fun obj(vararg pairs: Pair<String, Any?>) = pairs.joinToString(",", "{", "}") { (key, value) ->
        str(key) + ":" + when (value) {
            null -> "null"
            is String -> str(value)
            is Number, is Boolean -> value.toString()
            is RawJson -> value.text
            else -> str(value.toString())
        }
    }
    class RawJson(val text: String)
    fun raw(text: String) = RawJson(text)
}

/** One guest room: who is in it, and what the host shares. Thread-safe; every method locks the room. */
class GuestRoom(
    val name: String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
    durationMs: Long = GuestLimits.MAX_ROOM_MS
) {
    class Guest(val id: String, val name: String, val ip: String, val joinedAt: Long) { @Volatile var lastSeen: Long = joinedAt }
    class Message(val id: Long, val author: String, val host: Boolean, val text: String, val time: Long)
    class Poll(val id: String, val question: String, val options: List<String>) {
        val votes = LinkedHashMap<String, Int>(); var closed = false
    }
    class Form(val id: String, val title: String, val questions: List<String>) {
        val answers = LinkedHashMap<String, Pair<String, List<String>>>(); var closed = false
    }
    class SharedFile(val id: String, val name: String, val size: Long, val type: String)

    private class Bucket(var start: Long, var count: Int)

    val pin: String = (100_000 + random.nextInt(900_000)).toString()
    val startedAt = clock()
    val endsAt = startedAt + durationMs.coerceIn(60_000L, GuestLimits.MAX_ROOM_MS)
    private val guests = LinkedHashMap<String, Guest>()
    private val messages = ArrayDeque<Message>()
    private val announcements = ArrayDeque<Message>()
    private val polls = LinkedHashMap<String, Poll>()
    private val forms = LinkedHashMap<String, Form>()
    private val files = LinkedHashMap<String, SharedFile>()
    private val requests = HashMap<String, Bucket>()
    private val joins = HashMap<String, Bucket>()
    private val failures = HashMap<String, Int>()
    private val lastPost = HashMap<String, Long>()
    private var nextMessage = 1L
    @Volatile var closed = false; private set
    @Volatile var version = 0L; private set
    var onChange: (() -> Unit)? = null

    val ended get() = closed || clock() >= endsAt

    private fun changed() { version++; onChange?.invoke() }
    private fun token(bytes: Int = 16): String = ByteArray(bytes).also(random::nextBytes).joinToString("") { "%02x".format(it) }
    private fun clean(text: String?, max: Int) = text.orEmpty().replace("\r\n", "\n")
        .filter { it == '\n' || it >= ' ' && it != '\u007f' }.trim().take(max)

    /** General request budget per address, so one device cannot keep the host phone busy. */
    @Synchronized fun allow(ip: String): Boolean = take(requests, ip, GuestLimits.REQUESTS, GuestLimits.REQUEST_WINDOW_MS)

    private fun take(map: HashMap<String, Bucket>, key: String, limit: Int, window: Long): Boolean {
        val now = clock()
        if (map.size > 512) map.entries.removeIf { now - it.value.start > window }
        val bucket = map.getOrPut(key) { Bucket(now, 0) }
        if (now - bucket.start > window) { bucket.start = now; bucket.count = 0 }
        bucket.count++
        return bucket.count <= limit
    }

    /** Returns the new guest's session token. The PIN shown on the host phone keeps out people who only share the network. */
    @Synchronized fun join(ip: String, name: String?, pin: String?): String {
        if (ended) throw HttpError(410, "La sala terminó.")
        if ((failures[ip] ?: 0) >= GuestLimits.JOIN_LOCK_FAILURES) throw HttpError(429, "Demasiados intentos desde este dispositivo.")
        if (!take(joins, ip, GuestLimits.JOIN_ATTEMPTS, GuestLimits.JOIN_WINDOW_MS)) throw HttpError(429, "Espera un minuto e inténtalo de nuevo.")
        if (!MessageDigest.isEqual(this.pin.toByteArray(), pin.orEmpty().trim().toByteArray())) {
            failures[ip] = (failures[ip] ?: 0) + 1
            throw HttpError(403, "El código no coincide. Pídelo a quien abrió la sala.")
        }
        val display = clean(name, GuestLimits.MAX_NAME).replace('\n', ' ')
        if (display.isEmpty()) throw HttpError(400, "Escribe tu nombre.")
        expire()
        if (guests.size >= GuestLimits.MAX_GUESTS) throw HttpError(503, "La sala está llena.")
        val token = token()
        guests[token] = Guest(token(6), display, ip, clock())
        changed()
        return token
    }

    /** The guest behind a session cookie, only from the address that joined; idle guests expire. */
    @Synchronized fun guest(token: String?, ip: String): Guest? {
        if (token == null || token.length != 32 || ended) return null
        val guest = guests[token] ?: return null
        val now = clock()
        if (guest.ip != ip || now - guest.lastSeen > GuestLimits.IDLE_MS) return null
        guest.lastSeen = now
        return guest
    }

    @Synchronized fun leave(token: String) { if (guests.remove(token) != null) changed() }

    @Synchronized fun kick(guestId: String) { if (guests.entries.removeIf { it.value.id == guestId }) changed() }

    private fun expire() {
        val now = clock()
        if (guests.entries.removeIf { now - it.value.lastSeen > GuestLimits.IDLE_MS }) version++
    }

    @Synchronized fun post(guest: Guest?, text: String?) {
        if (ended) throw HttpError(410, "La sala terminó.")
        val body = clean(text, GuestLimits.MAX_TEXT)
        if (body.isEmpty()) throw HttpError(400, "El mensaje está vacío.")
        val key = guest?.id ?: "host"
        val now = clock()
        if (guest != null && now - (lastPost[key] ?: 0L) < GuestLimits.MESSAGE_GAP_MS) throw HttpError(429, "Espera un segundo.")
        lastPost[key] = now
        messages.addLast(Message(nextMessage++, guest?.name ?: name, guest == null, body, now))
        while (messages.size > GuestLimits.MAX_MESSAGES) messages.removeFirst()
        changed()
    }

    @Synchronized fun announce(text: String?) {
        val body = clean(text, GuestLimits.MAX_TEXT)
        require(body.isNotEmpty()) { "El anuncio está vacío." }
        announcements.addFirst(Message(nextMessage++, name, true, body, clock()))
        while (announcements.size > GuestLimits.MAX_ANNOUNCEMENTS) announcements.removeLast()
        changed()
    }

    @Synchronized fun createPoll(question: String?, options: List<String>): String {
        val q = clean(question, GuestLimits.MAX_TEXT).replace('\n', ' ')
        val opts = options.map { clean(it, 80).replace('\n', ' ') }.filter(String::isNotEmpty).distinct()
        require(q.isNotEmpty()) { "Escribe la pregunta." }
        require(opts.size in 2..GuestLimits.MAX_OPTIONS) { "Una encuesta necesita entre 2 y ${GuestLimits.MAX_OPTIONS} opciones." }
        require(polls.values.count { !it.closed } < GuestLimits.MAX_POLLS) { "Cierra una encuesta antes de abrir otra." }
        val poll = Poll(token(8), q, opts)
        polls[poll.id] = poll
        changed()
        return poll.id
    }

    @Synchronized fun closePoll(id: String) { polls[id]?.let { it.closed = true; changed() } }

    @Synchronized fun vote(guest: Guest, pollId: String?, option: String?) {
        val poll = polls[pollId] ?: throw HttpError(404, "Esa encuesta ya no está.")
        if (poll.closed || ended) throw HttpError(409, "La encuesta está cerrada.")
        val index = option?.toIntOrNull()?.takeIf { it in poll.options.indices } ?: throw HttpError(400, "Elige una opción.")
        poll.votes[guest.id] = index
        changed()
    }

    @Synchronized fun createForm(title: String?, questions: List<String>): String {
        val t = clean(title, 80).replace('\n', ' ')
        val qs = questions.map { clean(it, 200).replace('\n', ' ') }.filter(String::isNotEmpty)
        require(t.isNotEmpty()) { "Escribe un título." }
        require(qs.size in 1..GuestLimits.MAX_QUESTIONS) { "Un formulario lleva entre 1 y ${GuestLimits.MAX_QUESTIONS} preguntas." }
        require(forms.values.count { !it.closed } < GuestLimits.MAX_FORMS) { "Cierra un formulario antes de abrir otro." }
        val form = Form(token(8), t, qs)
        forms[form.id] = form
        changed()
        return form.id
    }

    @Synchronized fun closeForm(id: String) { forms[id]?.let { it.closed = true; changed() } }

    @Synchronized fun answer(guest: Guest, formId: String?, values: Map<String, String>) {
        val form = forms[formId] ?: throw HttpError(404, "Ese formulario ya no está.")
        if (form.closed || ended) throw HttpError(409, "El formulario está cerrado.")
        val answers = form.questions.indices.map { clean(values["a$it"], GuestLimits.MAX_TEXT) }
        if (answers.all(String::isEmpty)) throw HttpError(400, "Responde al menos una pregunta.")
        form.answers[guest.id] = guest.name to answers
        changed()
    }

    @Synchronized fun addFile(name: String, size: Long, type: String): String {
        require(files.size < GuestLimits.MAX_FILES) { "Puedes compartir hasta ${GuestLimits.MAX_FILES} archivos." }
        val id = token(8)
        files[id] = SharedFile(id, clean(name, 120).replace('\n', ' ').ifEmpty { "archivo" }, size, type)
        changed()
        return id
    }

    @Synchronized fun removeFile(id: String) { if (files.remove(id) != null) changed() }

    @Synchronized fun file(id: String?): SharedFile? = files[id]

    @Synchronized fun close() { closed = true; guests.clear(); changed() }

    /** What a guest sees. Never includes other guests' tokens or addresses. */
    @Synchronized fun guestView(guest: Guest): String = Json.obj(
        "room" to name, "you" to guest.name, "endsAt" to endsAt, "version" to version,
        "announcements" to Json.raw(Json.arr(announcements.map { Json.obj("text" to it.text, "time" to it.time) })),
        "messages" to Json.raw(Json.arr(messages.map {
            Json.obj("id" to it.id, "author" to it.author, "host" to it.host, "text" to it.text, "time" to it.time)
        })),
        "polls" to Json.raw(Json.arr(polls.values.map { poll ->
            val tally = IntArray(poll.options.size).also { counts -> poll.votes.values.forEach { counts[it]++ } }
            Json.obj("id" to poll.id, "question" to poll.question, "closed" to poll.closed,
                "options" to Json.raw(Json.arr(poll.options.map(Json::str))), "votes" to Json.raw(Json.arr(tally.map(Int::toString))),
                "mine" to poll.votes[guest.id])
        })),
        "forms" to Json.raw(Json.arr(forms.values.filter { !it.closed }.map { form ->
            Json.obj("id" to form.id, "title" to form.title, "questions" to Json.raw(Json.arr(form.questions.map(Json::str))),
                "answered" to (guest.id in form.answers))
        })),
        "files" to Json.raw(Json.arr(files.values.map { Json.obj("id" to it.id, "name" to it.name, "size" to it.size) }))
    )

    /** What the host's own phone shows. */
    @Synchronized fun hostSnapshot(): HostSnapshot {
        expire()
        return HostSnapshot(guests.values.map { it.id to it.name }, messages.toList(), announcements.toList(),
            polls.values.map { p -> Triple(p, IntArray(p.options.size).also { c -> p.votes.values.forEach { c[it]++ } }.toList(), p.votes.size) },
            forms.values.map { it to it.answers.values.toList() }, files.values.toList())
    }

    class HostSnapshot(
        val guests: List<Pair<String, String>>,
        val messages: List<Message>,
        val announcements: List<Message>,
        val polls: List<Triple<Poll, List<Int>, Int>>,
        val forms: List<Pair<Form, List<Pair<String, List<String>>>>>,
        val files: List<SharedFile>
    )
}

/**
 * Routes one portal request. [host] is the exact "address:port" the server is bound to: any other
 * Host header is refused, which blocks DNS-rebinding pages from reaching the portal.
 */
class GuestRouter(private val room: GuestRoom, private val host: String, private val asset: (String) -> ByteArray?) {
    companion object {
        const val COOKIE = "wesh_guest"
        private val assets = mapOf("/" to ("index.html" to "text/html; charset=utf-8"),
            "/guest.js" to ("guest.js" to "text/javascript; charset=utf-8"), "/guest.css" to ("guest.css" to "text/css; charset=utf-8"))
    }

    fun handle(request: HttpRequest, ip: String): HttpResponse {
        if (request.header("host") != host) return HttpResponse.error(421, "host")
        if (!room.allow(ip)) return HttpResponse.error(429, "Demasiadas solicitudes. Espera unos segundos.")
        assets[request.path]?.let { (name, type) ->
            if (request.method != "GET") return HttpResponse.error(405, "method")
            val bytes = asset(name) ?: return HttpResponse.error(404, "missing")
            return HttpResponse(200, type, bytes)
        }
        if (!request.path.startsWith("/api/")) return HttpResponse.error(404, "No existe.")
        if (request.method == "POST") {
            val origin = request.header("origin")
            if (origin != null && origin != "http://$host") return HttpResponse.error(403, "origin")
            if (request.header("content-type")?.substringBefore(';')?.trim() != "application/x-www-form-urlencoded") return HttpResponse.error(400, "type")
        }
        return try { api(request, ip) } catch (error: HttpError) { HttpResponse.error(error.status, error.message.orEmpty()) }
    }

    private fun api(request: HttpRequest, ip: String): HttpResponse {
        val token = request.cookie(COOKIE)
        if (request.path == "/api/join") {
            if (request.method != "POST") throw HttpError(405, "method")
            val form = request.form()
            val session = room.join(ip, form["name"], form["pin"])
            val age = ((room.endsAt - System.currentTimeMillis()) / 1000).coerceIn(60, GuestLimits.MAX_ROOM_MS / 1000)
            return HttpResponse.json(200, """{"ok":true}""", listOf("Set-Cookie" to "$COOKIE=$session; Path=/; HttpOnly; SameSite=Strict; Max-Age=$age"))
        }
        if (room.ended) throw HttpError(410, "La sala terminó.")
        val guest = room.guest(token, ip) ?: throw HttpError(401, "Entra con tu nombre y el código de la sala.")
        return when ("${request.method} ${request.path}") {
            "GET /api/state" -> HttpResponse.json(200, room.guestView(guest))
            "GET /api/live" -> {
                if (request.header("origin") != "http://$host") throw HttpError(403, "origin")
                val key = request.header("sec-websocket-key") ?: throw HttpError(400, "key")
                if (request.header("upgrade")?.lowercase() != "websocket") throw HttpError(400, "upgrade")
                HttpResponse(101, type = "", headers = listOf("Upgrade" to "websocket", "Connection" to "Upgrade",
                    "Sec-WebSocket-Accept" to GuestSocket.accept(key)), upgrade = true)
            }
            "GET /api/file" -> {
                val file = room.file(request.query["id"]) ?: throw HttpError(404, "Ese archivo ya no está.")
                HttpResponse(200, "application/octet-stream", file = file.id, headers = listOf(
                    "Content-Disposition" to "attachment; filename=\"${file.name.filter { it.code in 32..126 && it != '"' && it != '\\' }.ifEmpty { "archivo" }}\"; filename*=UTF-8''${
                        java.net.URLEncoder.encode(file.name, "UTF-8").replace("+", "%20")}"))
            }
            "POST /api/message" -> { room.post(guest, request.form()["text"]); ok() }
            "POST /api/vote" -> { val form = request.form(); room.vote(guest, form["poll"], form["option"]); ok() }
            "POST /api/form" -> { val form = request.form(); room.answer(guest, form["form"], form); ok() }
            "POST /api/leave" -> { room.leave(token!!); HttpResponse.json(200, """{"ok":true}""", listOf("Set-Cookie" to "$COOKIE=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0")) }
            else -> throw HttpError(404, "No existe.")
        }
    }

    private fun ok() = HttpResponse.json(200, """{"ok":true}""")
}
