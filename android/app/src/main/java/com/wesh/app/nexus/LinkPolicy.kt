package com.wesh.app.nexus

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.IDN
import java.net.URI

/**
 * WESH Link (WESH NEXT Block F): a phone with Internet fetches a few web pages for contacts its
 * owner chose, from sites its owner chose. It is not a proxy: only GET over HTTPS to an allowed
 * site, only public addresses, only text back, within a daily quota per contact.
 *
 * Requests and answers travel as ordinary end-to-end encrypted chat messages, so the owner of the
 * gateway sees every address asked of their phone, and the person asking sees every answer.
 */
object LinkPolicy {
    const val MAX_URL = 2048
    const val MAX_HOSTS = 30
    const val MAX_REDIRECTS = 3
    const val MAX_HEADER_BYTES = 16 * 1024
    /** The most a page may weigh as received. The text sent back is never larger. */
    const val MAX_BODY_BYTES = 1024 * 1024
    const val MAX_TEXT_BYTES = 512 * 1024
    const val DEFAULT_DAILY_REQUESTS = 20
    const val DEFAULT_DAILY_BYTES = 2L * 1024 * 1024
    val DAILY_REQUEST_CHOICES = listOf(5, 20, 50)
    val DAILY_BYTE_CHOICES = listOf(512L * 1024, 2L * 1024 * 1024, 10L * 1024 * 1024)
    val TEXT_TYPES = setOf("text/plain", "text/html", "application/json", "application/xhtml+xml", "text/markdown", "text/csv")

    data class Target(val host: String, val path: String) {
        val url get() = "https://$host$path"
    }

    /** Why a gateway turned a request down. The text is what the person asking reads. */
    enum class Refusal(val text: String) {
        OFF("WESH Link no está disponible para ti en este teléfono"),
        BAD_URL("La dirección no es válida. Solo se aceptan direcciones https://"),
        SITE("Ese sitio no está en la lista que eligió quien comparte WESH Link"),
        ADDRESS("Ese sitio apunta a una red privada, así que no se consulta"),
        QUOTA("Ya usaste lo que te corresponde hoy"),
        TOO_BIG("La página pesa demasiado"),
        TYPE("La página no es texto"),
        NETWORK("No se pudo conectar con el sitio"),
        METERED("Ahora mismo este teléfono solo tiene datos móviles"),
        REDIRECTS("El sitio redirigió demasiadas veces"),
    }

    class Refused(val reason: Refusal) : IOException(reason.text)

    /** Parses an address a person typed. Only https on the standard port, no user name, no literal IP. */
    fun target(text: String): Target? {
        val raw = text.trim()
        if (raw.isEmpty() || raw.length > MAX_URL || raw.any { it.isWhitespace() || it.isISOControl() }) return null
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        if (!"https".equals(uri.scheme, ignoreCase = true) || uri.rawUserInfo != null) return null
        if (uri.port != -1 && uri.port != 443) return null
        // java.net.URI leaves host empty for non-ASCII names; the authority then holds the name alone.
        val name = uri.host ?: uri.authority?.takeIf { ':' !in it && '@' !in it } ?: return null
        val host = normalizeHost(name) ?: return null
        // Non-ASCII letters in the path or query are sent percent-encoded as UTF-8.
        val ascii = runCatching { URI(uri.toASCIIString()) }.getOrNull() ?: return null
        val path = (ascii.rawPath?.ifEmpty { "/" } ?: "/") + (ascii.rawQuery?.let { "?$it" } ?: "")
        if (!path.startsWith("/")) return null
        return Target(host, path)
    }

    /** Lower-case ASCII host name, or null for an IP literal or anything that is not a DNS name. */
    fun normalizeHost(text: String): String? {
        val trimmed = text.trim().trimEnd('.')
        if (trimmed.isEmpty() || trimmed.startsWith("[")) return null
        val ascii = runCatching { IDN.toASCII(trimmed, IDN.USE_STD3_ASCII_RULES) }.getOrNull()?.lowercase() ?: return null
        if (ascii.length > 253 || !ascii.contains('.')) return null
        val labels = ascii.split('.')
        if (labels.any { it.isEmpty() || it.length > 63 }) return null
        // A host made only of digits and dots is an IPv4 literal in disguise.
        if (labels.last().all { it.isDigit() }) return null
        if (ascii == "localhost" || ascii.endsWith(".localhost") || ascii.endsWith(".local") || ascii.endsWith(".internal")) return null
        return ascii
    }

    /** Whether [host] is one of the sites the owner allowed, or a subdomain of one. */
    fun hostAllowed(host: String, allowed: Collection<String>): Boolean =
        allowed.any { site -> host == site || host.endsWith(".$site") }

    /**
     * Whether a resolved address is a public unicast address. Private, local, shared, reserved,
     * documentation and multicast ranges are refused, also when wrapped inside IPv6.
     */
    fun publicAddress(address: ByteArray): Boolean = when (address.size) {
        4 -> publicV4(address)
        16 -> publicV6(address)
        else -> false
    }

    private fun publicV4(a: ByteArray): Boolean {
        val b0 = a[0].toInt() and 0xff
        val b1 = a[1].toInt() and 0xff
        val b2 = a[2].toInt() and 0xff
        return when {
            b0 == 0 || b0 == 10 || b0 == 127 -> false
            b0 == 100 && b1 in 64..127 -> false
            b0 == 169 && b1 == 254 -> false
            b0 == 172 && b1 in 16..31 -> false
            b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2) -> false
            b0 == 192 && b1 == 88 && b2 == 99 -> false
            b0 == 192 && b1 == 168 -> false
            b0 == 198 && (b1 == 18 || b1 == 19) -> false
            b0 == 198 && b1 == 51 && b2 == 100 -> false
            b0 == 203 && b1 == 0 && b2 == 113 -> false
            b0 >= 224 -> false
            else -> true
        }
    }

    private fun publicV6(a: ByteArray): Boolean {
        val words = IntArray(8) { ((a[it * 2].toInt() and 0xff) shl 8) or (a[it * 2 + 1].toInt() and 0xff) }
        val v4 = { offset: Int -> a.copyOfRange(offset, offset + 4) }
        return when {
            words.all { it == 0 } -> false
            words.take(7).all { it == 0 } && words[7] == 1 -> false
            // IPv4-mapped, IPv4-compatible and NAT64 addresses carry an IPv4 address that decides.
            words.take(5).all { it == 0 } && words[5] == 0xffff -> publicV4(v4(12))
            words.take(6).all { it == 0 } -> publicV4(v4(12))
            words[0] == 0x64 && words[1] == 0xff9b && words.slice(2..5).all { it == 0 } -> publicV4(v4(12))
            words[0] == 0x2002 -> publicV4(v4(2))
            words[0] == 0x2001 && words[1] == 0 -> false
            words[0] == 0x2001 && words[1] == 0x0db8 -> false
            words[0] == 0x0100 && words.slice(1..3).all { it == 0 } -> false
            words[0] and 0xfe00 == 0xfc00 -> false
            words[0] and 0xffc0 == 0xfe80 -> false
            words[0] and 0xffc0 == 0xfec0 -> false
            words[0] and 0xff00 == 0xff00 -> false
            else -> true
        }
    }

    data class Usage(val requests: Int, val bytes: Long)
    data class Quota(val requests: Int, val bytes: Long)

    /** Whether one more request fits today's quota. Answers are counted after they are sent. */
    fun withinQuota(usage: Usage, quota: Quota): Boolean = usage.requests < quota.requests && usage.bytes < quota.bytes

    /** The UTC day number used to reset quotas. */
    fun day(nowMs: Long): Long = Math.floorDiv(nowMs, 86_400_000L)

    fun mediaType(contentType: String?): String = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()

    fun charset(contentType: String?): String? = contentType?.split(';')?.drop(1)
        ?.map { it.trim() }?.firstOrNull { it.startsWith("charset=", ignoreCase = true) }
        ?.substringAfter('=')?.trim('"', ' ')?.takeIf { it.isNotEmpty() }
}

/** The messages a requester and a gateway exchange, readable as text in any version of WESH. */
object LinkMessage {
    const val OFFER = "[WESH Link] Disponible"
    const val WITHDRAW = "[WESH Link] Ya no disponible"
    const val REQUEST = "[WESH Link] Pedido"
    const val ANSWER = "[WESH Link] Respuesta"
    const val REFUSED = "[WESH Link] No se pudo"

    sealed interface Parsed
    data class Offer(val sites: List<String>, val dailyRequests: Int) : Parsed
    data object Withdraw : Parsed
    data class Request(val target: LinkPolicy.Target) : Parsed
    data class Answer(val url: String, val status: Int, val bytes: Int) : Parsed
    data class Refusal(val url: String, val reason: String) : Parsed

    fun offer(sites: List<String>, dailyRequests: Int) =
        "$OFFER\nSitios: ${sites.joinToString(", ")}\nHasta $dailyRequests pedidos al día"

    fun request(target: LinkPolicy.Target) = "$REQUEST\n${target.url}"

    fun answer(target: LinkPolicy.Target, status: Int, bytes: Int) =
        "$ANSWER\n${target.url}\nEstado: $status · $bytes bytes de texto"

    fun refused(url: String, reason: LinkPolicy.Refusal) = "$REFUSED\n${url.take(LinkPolicy.MAX_URL)}\nMotivo: ${reason.text}"

    fun parse(body: String): Parsed? {
        val lines = body.split('\n')
        return when (lines.firstOrNull()) {
            REQUEST -> if (lines.size == 2) LinkPolicy.target(lines[1])?.let(::Request) else null
            WITHDRAW -> if (lines.size == 1) Withdraw else null
            OFFER -> {
                if (lines.size != 3 || !lines[1].startsWith("Sitios: ")) return null
                val sites = lines[1].removePrefix("Sitios: ").split(", ").mapNotNull(LinkPolicy::normalizeHost)
                val count = lines[2].removePrefix("Hasta ").removeSuffix(" pedidos al día").toIntOrNull()
                if (sites.isEmpty() || count == null || count <= 0) null else Offer(sites, count)
            }
            ANSWER -> {
                if (lines.size != 3) return null
                val status = lines[2].removePrefix("Estado: ").substringBefore(" · ").toIntOrNull() ?: return null
                val bytes = lines[2].substringAfter(" · ").removeSuffix(" bytes de texto").toIntOrNull() ?: return null
                Answer(lines[1], status, bytes)
            }
            REFUSED -> if (lines.size == 3 && lines[2].startsWith("Motivo: ")) Refusal(lines[1], lines[2].removePrefix("Motivo: ")) else null
            else -> null
        }
    }
}

/** A minimal HTTP/1.1 response reader with hard limits, for one GET with Connection: close. */
object LinkHttp {
    data class Response(val status: Int, val headers: Map<String, String>, val body: ByteArray)

    fun request(target: LinkPolicy.Target): ByteArray = (
        "GET ${target.path} HTTP/1.1\r\nHost: ${target.host}\r\nUser-Agent: WESH-Link/1\r\n" +
            "Accept: text/html, text/plain, application/json;q=0.9\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n"
        ).toByteArray(Charsets.US_ASCII)

    fun read(input: InputStream, maxBody: Int = LinkPolicy.MAX_BODY_BYTES): Response {
        val statusLine = line(input, LinkPolicy.MAX_HEADER_BYTES)
        val parts = statusLine.split(' ', limit = 3)
        if (parts.size < 2 || !parts[0].startsWith("HTTP/1.")) throw IOException("Not HTTP")
        val status = parts[1].toIntOrNull()?.takeIf { it in 100..599 } ?: throw IOException("Bad status")
        val headers = LinkedHashMap<String, String>()
        var total = statusLine.length
        while (true) {
            val header = line(input, LinkPolicy.MAX_HEADER_BYTES)
            total += header.length + 2
            if (total > LinkPolicy.MAX_HEADER_BYTES) throw IOException("Headers too large")
            if (header.isEmpty()) break
            val colon = header.indexOf(':')
            if (colon <= 0) throw IOException("Bad header")
            val name = header.substring(0, colon).trim().lowercase()
            val value = header.substring(colon + 1).trim()
            headers[name] = headers[name]?.let { "$it, $value" } ?: value
        }
        if (status in 100..199 || status == 204 || status == 304) return Response(status, headers, ByteArray(0))
        val body = when {
            headers["transfer-encoding"]?.lowercase()?.contains("chunked") == true -> chunked(input, maxBody)
            headers["content-length"] != null -> {
                val length = headers["content-length"]!!.toLongOrNull()?.takeIf { it >= 0 } ?: throw IOException("Bad length")
                if (length > maxBody) throw LinkPolicy.Refused(LinkPolicy.Refusal.TOO_BIG)
                exactly(input, length.toInt())
            }
            else -> untilClose(input, maxBody)
        }
        return Response(status, headers, body)
    }

    private fun line(input: InputStream, max: Int): String {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) throw IOException("Connection closed")
            if (b == '\n'.code) break
            if (out.size() >= max) throw IOException("Line too long")
            out.write(b)
        }
        val bytes = out.toByteArray()
        val end = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
        return String(bytes, 0, end, Charsets.ISO_8859_1)
    }

    private fun exactly(input: InputStream, length: Int): ByteArray {
        val out = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(out, read, length - read)
            if (n < 0) throw IOException("Truncated body")
            read += n
        }
        return out
    }

    private fun chunked(input: InputStream, maxBody: Int): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val size = line(input, 1024).substringBefore(';').trim().toIntOrNull(16) ?: throw IOException("Bad chunk")
            if (size < 0) throw IOException("Bad chunk")
            if (size == 0) break
            if (out.size().toLong() + size > maxBody) throw LinkPolicy.Refused(LinkPolicy.Refusal.TOO_BIG)
            out.write(exactly(input, size))
            if (line(input, 2).isNotEmpty()) throw IOException("Bad chunk end")
        }
        // Trailers, if any, end with an empty line.
        var trailers = 0
        while (line(input, LinkPolicy.MAX_HEADER_BYTES).isNotEmpty()) if (++trailers > 32) throw IOException("Too many trailers")
        return out.toByteArray()
    }

    private fun untilClose(input: InputStream, maxBody: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (out.size().toLong() + n > maxBody) throw LinkPolicy.Refused(LinkPolicy.Refusal.TOO_BIG)
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }
}

/**
 * Turns a page into plain text so nothing received is ever run: scripts, styles and markup are
 * dropped, common entities decoded, links kept as their address after the text.
 */
object LinkText {
    private val dropBlocks = Regex("(?is)<(script|style|noscript|template|svg|iframe|object)\\b.*?</\\1\\s*>")
    private val comments = Regex("(?s)<!--.*?-->")
    private val anchors = Regex("(?is)<a\\b[^>]*\\bhref\\s*=\\s*(\"([^\"]*)\"|'([^']*)')[^>]*>(.*?)</a\\s*>")
    private val breaks = Regex("(?i)<(br|/p|/div|/ul|/ol|/h[1-6]|/tr|/section|/article|/header|/footer)\\b[^>]*>")
    private val items = Regex("(?i)<li\\b[^>]*>")
    private val tags = Regex("(?s)<[^>]*>")
    private val numeric = Regex("&#(x[0-9a-fA-F]{1,6}|[0-9]{1,7});")
    private val named = mapOf("&nbsp;" to " ", "&amp;" to "&", "&lt;" to "<", "&gt;" to ">", "&quot;" to "\"", "&#39;" to "'", "&apos;" to "'")

    fun fromHtml(html: String): String {
        var text = comments.replace(html, "")
        text = dropBlocks.replace(text, "")
        text = anchors.replace(text) { m ->
            val href = m.groupValues[2].ifEmpty { m.groupValues[3] }
            val label = m.groupValues[4]
            if (href.startsWith("https://") || href.startsWith("http://")) "$label ($href)" else label
        }
        text = items.replace(text, "\n• ")
        text = breaks.replace(text, "\n")
        text = tags.replace(text, "")
        text = decode(text)
        return tidy(text)
    }

    fun decode(text: String): String {
        var out = numeric.replace(text) { m ->
            val value = m.groupValues[1]
            val code = if (value.startsWith("x")) value.drop(1).toIntOrNull(16) else value.toIntOrNull()
            if (code == null || code == 0 || code > 0x10FFFF || code in 0xD800..0xDFFF) "" else String(Character.toChars(code))
        }
        for ((entity, value) in named) out = out.replace(entity, value)
        return out
    }

    fun tidy(text: String): String = text.replace("\r\n", "\n").replace('\r', '\n')
        .filter { it == '\n' || it == '\t' || !it.isISOControl() }
        .lines().joinToString("\n") { it.trim().replace(Regex("[ \\t]+"), " ") }
        .replace(Regex("\n{3,}"), "\n\n").trim()

    /** Cuts [text] so its UTF-8 form fits [max] bytes, never splitting a character. */
    fun cut(text: String, max: Int = LinkPolicy.MAX_TEXT_BYTES): String {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size <= max) return text
        var end = max
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
        return String(bytes, 0, end, Charsets.UTF_8) + "\n\n[Texto recortado por WESH Link]"
    }
}
