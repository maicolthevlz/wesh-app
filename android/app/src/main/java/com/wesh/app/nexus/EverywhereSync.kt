package com.wesh.app.nexus

/**
 * WESH Everywhere (WESH NEXT Block F): what two of the same person's devices tell each other.
 *
 * The messages travel as ordinary end-to-end encrypted chat messages between two devices that
 * verified each other in person, so nothing new has to be trusted. A device only acts on them when
 * its owner marked the sender as one of their own devices, and only sends them to devices it marked
 * the same way. The first line is plain words, so an older WESH shows readable text.
 */
sealed class EverywhereMessage {
    data class Note(val id: String, val changedAtMs: Long, val text: String) : EverywhereMessage()
    data class NoteRemoved(val id: String, val changedAtMs: Long) : EverywhereMessage()
    data class Clipboard(val text: String) : EverywhereMessage()
}

data class NoteVersion(val changedAtMs: Long, val origin: String, val removed: Boolean)

object EverywhereSync {
    const val NOTE = "[WESH Everywhere] Nota"
    const val NOTE_REMOVED = "[WESH Everywhere] Nota borrada"
    const val CLIPBOARD = "[WESH Everywhere] Portapapeles"
    /** Leaves room for the header lines inside the chat's 4096-byte message limit. */
    const val MAX_NOTE_BYTES = 3800
    const val MAX_CLIPBOARD_BYTES = 3900
    const val MAX_NOTES = 1000
    /** A note dated further ahead than this is treated as a clock error and refused. */
    const val MAX_CLOCK_SKEW_MS = 24L * 60 * 60 * 1000
    private val id = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    private const val CHANGED = "Cambio: "

    fun validId(value: String) = id.matches(value)

    fun noteFits(text: String) = text.isNotBlank() && text.encodeToByteArray().size <= MAX_NOTE_BYTES && text.none { it == '\u0000' }

    fun clipboardFits(text: String) = text.isNotEmpty() && text.encodeToByteArray().size <= MAX_CLIPBOARD_BYTES && text.none { it == '\u0000' }

    fun encode(message: EverywhereMessage): String = when (message) {
        is EverywhereMessage.Note -> {
            require(validId(message.id) && message.changedAtMs >= 0 && noteFits(message.text))
            "$NOTE\n${message.id}\n$CHANGED${message.changedAtMs}\n${message.text}"
        }
        is EverywhereMessage.NoteRemoved -> {
            require(validId(message.id) && message.changedAtMs >= 0)
            "$NOTE_REMOVED\n${message.id}\n$CHANGED${message.changedAtMs}"
        }
        is EverywhereMessage.Clipboard -> {
            require(clipboardFits(message.text))
            "$CLIPBOARD\n${message.text}"
        }
    }

    fun parse(body: String): EverywhereMessage? {
        val lines = body.split('\n')
        return when (lines.firstOrNull()) {
            NOTE -> {
                if (lines.size < 4 || !validId(lines[1])) return null
                val time = changed(lines[2]) ?: return null
                val text = lines.drop(3).joinToString("\n")
                if (!noteFits(text)) null else EverywhereMessage.Note(lines[1], time, text)
            }
            NOTE_REMOVED -> {
                if (lines.size != 3 || !validId(lines[1])) return null
                EverywhereMessage.NoteRemoved(lines[1], changed(lines[2]) ?: return null)
            }
            CLIPBOARD -> lines.drop(1).joinToString("\n").takeIf { lines.size >= 2 && clipboardFits(it) }?.let { EverywhereMessage.Clipboard(it) }
            else -> null
        }
    }

    private fun changed(line: String): Long? =
        line.takeIf { it.startsWith(CHANGED) }?.removePrefix(CHANGED)?.toLongOrNull()?.takeIf { it >= 0 }

    /**
     * Last change wins. When two devices changed a note at the same millisecond, the one whose
     * fingerprint sorts last wins on both, so both end up with the same note without talking again.
     */
    fun wins(incoming: NoteVersion, local: NoteVersion?, nowMs: Long): Boolean {
        if (incoming.changedAtMs > nowMs + MAX_CLOCK_SKEW_MS) return false
        if (local == null) return true
        if (incoming.changedAtMs != local.changedAtMs) return incoming.changedAtMs > local.changedAtMs
        if (incoming.origin != local.origin) return incoming.origin > local.origin
        return incoming.removed && !local.removed
    }

    /** A note's title in lists: its first line that isn't blank, cut to 80 characters. */
    fun title(text: String): String =
        text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.let { if (it.length > 80) it.take(79) + "…" else it } ?: "Nota"
}
