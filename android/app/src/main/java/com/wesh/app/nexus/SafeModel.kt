package com.wesh.app.nexus

import java.util.Locale

/**
 * WESH Safe (WESH NEXT Block F): the messages that ask for or offer help.
 *
 * They travel as ordinary end-to-end encrypted chat messages, so they keep the chat's real delivery
 * receipts and nothing new has to be trusted. The first line names the kind in plain words, so a
 * phone with an older WESH shows readable text instead of an unknown packet. Location is included
 * only when the person chose to share it for that one message.
 */
enum class SafeKind(val header: String, val urgent: Boolean) {
    SOS("[WESH Safe] Pido ayuda (SOS)", true),
    HELP("[WESH Safe] Necesito ayuda", true),
    CHECK("[WESH Safe] ¿Estás bien?", false),
    OK("[WESH Safe] Estoy bien", false),
    POINT("[WESH Safe] Punto de encuentro", false),
    /** Live location for a set time: the same message is edited with each new reading. */
    LIVE("[WESH Safe] Ubicación en vivo", false);

    companion object {
        fun of(code: String?): SafeKind? = values().firstOrNull { it.name.equals(code, ignoreCase = true) }
    }
}

data class SafeLocation(val latitude: Double, val longitude: Double, val accuracyM: Int?, val atMs: Long?) {
    init {
        require(latitude.isFinite() && latitude in -90.0..90.0) { "Latitud fuera de rango" }
        require(longitude.isFinite() && longitude in -180.0..180.0) { "Longitud fuera de rango" }
        require(accuracyM == null || accuracyM in 0..100_000) { "Precisión fuera de rango" }
    }
}

data class SafeMessage(val kind: SafeKind, val title: String, val note: String, val location: SafeLocation?)

object SafeModel {
    const val MAX_NOTE = 2800
    const val MAX_TITLE = 80
    const val MAX_INFO = 1500
    private const val LOCATION_PREFIX = "Ubicación: "
    private val location = Regex(
        """Ubicación: (-?\d{1,2}\.\d{5}), (-?\d{1,3}\.\d{5})(?: \(±(\d{1,6}) m\))?"""
    )

    fun encode(message: SafeMessage): String {
        val title = clean(message.title, MAX_TITLE, singleLine = true)
        val note = clean(message.note, MAX_NOTE, singleLine = false)
        require(message.kind != SafeKind.POINT || title.isNotEmpty()) { "El punto de encuentro necesita un nombre" }
        val lines = mutableListOf(if (message.kind == SafeKind.POINT) "${message.kind.header}: $title" else message.kind.header)
        if (note.isNotEmpty()) lines += note
        message.location?.let { lines += locationLine(it) }
        return lines.joinToString("\n")
    }

    /** The Safe message in a chat body, or null for any other text. */
    fun parse(body: String?): SafeMessage? {
        if (body == null || body.length > 4096) return null
        val lines = body.split('\n')
        val first = lines.first()
        val kind = SafeKind.values().firstOrNull {
            if (it == SafeKind.POINT) first.startsWith(it.header + ": ") else first == it.header
        } ?: return null
        val title = if (kind == SafeKind.POINT) first.removePrefix(kind.header + ": ").trim() else ""
        if (kind == SafeKind.POINT && title.isEmpty()) return null
        val rest = lines.drop(1)
        val place = rest.lastOrNull()?.let { location.matchEntire(it) }?.let {
            runCatching {
                SafeLocation(it.groupValues[1].toDouble(), it.groupValues[2].toDouble(),
                    it.groupValues[3].takeIf(String::isNotEmpty)?.toInt(), null)
            }.getOrNull()
        }
        val note = (if (place != null) rest.dropLast(1) else rest).joinToString("\n").trim()
        return SafeMessage(kind, title, note, place)
    }

    fun locationLine(place: SafeLocation): String {
        val base = LOCATION_PREFIX + String.format(Locale.ROOT, "%.5f, %.5f", place.latitude, place.longitude)
        return if (place.accuracyM != null) "$base (±${place.accuracyM} m)" else base
    }

    /** Emergency information the person wrote about themselves, kept to a bounded single block. */
    fun cleanInfo(text: String): String = clean(text, MAX_INFO, singleLine = false)

    private fun clean(text: String, max: Int, singleLine: Boolean): String {
        val normalised = text.replace("\r\n", "\n").replace('\r', '\n')
            .filter { it == '\n' || !it.isISOControl() }
            .let { if (singleLine) it.replace('\n', ' ') else it }
            .lines().joinToString("\n") { it.trimEnd() }.trim()
        require(normalised.length <= max) { "Texto demasiado largo" }
        // A note line that imitates a header or a location would change how the message is read.
        require(normalised.lines().none { line ->
            SafeKind.values().any { line.startsWith(it.header) } || line.startsWith(LOCATION_PREFIX)
        }) { "El texto no puede imitar una línea de WESH Safe" }
        return normalised
    }
}
