package com.wesh.app.nexus

/**
 * WESH Content 1 (WESH NEXT Block C, Chats 2.0): reactions, edits and requests to delete, sent as
 * versioned actions about a message the two people already share. Replies are ordinary messages
 * that also name the message they answer.
 *
 * Who may do what is decided here, on both phones, from facts each phone holds itself:
 * - anyone in the chat may react to a message that is still there;
 * - only the author may edit a text message, for [EDIT_WINDOW_MS] after sending it;
 * - only the author may ask the other phone to delete a message. The other phone says whether it
 *   did, and nobody is told it was erased unless that phone answered so;
 * - either person may set the chat's timer for temporary messages (kind 4, about no message).
 */
enum class ContentKind(val code: Int) {
    REACTION(1), EDIT(2), DELETE(3), TIMER(4),
    /** The receiver of a once-only voice note or photo heard or saw it; sent back to its author. */
    PLAYED(5),
    /** WESH Zones: the time a zone message was written, sent by its author after handing it to a late member. */
    ZONE_TIME(6);

    companion object {
        fun of(code: Int): ContentKind? = entries.firstOrNull { it.code == code }
    }
}

/** What the receiving phone knows about the message an action is about. */
data class ContentTarget(val fromPeer: Boolean, val deleted: Boolean, val hasFile: Boolean)

object ContentRules {
    const val VERSION = 1
    const val EDIT_WINDOW_MS = 15L * 60 * 1000
    const val MAX_REACTION = 16
    const val MAX_TEXT_BYTES = 4096
    /** Temporary message timers in seconds: off, 1 day, 7 days, 90 days. */
    val TIMERS = listOf(0L, 86_400L, 604_800L, 7_776_000L)

    fun validTimer(text: String): Boolean = text.toLongOrNull() in TIMERS && text == text.toLongOrNull().toString()

    enum class Decision { APPLY, IGNORE }

    /** An empty reaction removes the one this person had set. */
    fun validReaction(text: String): Boolean =
        text.isEmpty() || (text.length <= MAX_REACTION && text.none { it.isISOControl() || it.isWhitespace() })

    fun validText(text: String): Boolean =
        text.isNotBlank() && text.encodeToByteArray().size <= MAX_TEXT_BYTES

    /** Whether this phone lets its own person edit a message they sent. */
    fun canEdit(outgoing: Boolean, sentAt: Long, now: Long, deleted: Boolean, hasFile: Boolean): Boolean =
        outgoing && !deleted && !hasFile && now >= sentAt && now - sentAt <= EDIT_WINDOW_MS

    fun canRequestDelete(outgoing: Boolean, deleted: Boolean): Boolean = outgoing && !deleted

    /**
     * Whether an action from the peer is applied here. Anything unknown, for an unknown or erased
     * message, or not allowed for its sender is answered "not applied" and changes nothing.
     */
    fun accept(version: Int, kind: Int, text: String, target: ContentTarget?): Decision {
        if (version == VERSION && kind == ContentKind.TIMER.code) return if (validTimer(text)) Decision.APPLY else Decision.IGNORE
        if (version != VERSION || target == null || target.deleted) return Decision.IGNORE
        return when (ContentKind.of(kind)) {
            ContentKind.REACTION -> if (validReaction(text)) Decision.APPLY else Decision.IGNORE
            ContentKind.EDIT -> if (target.fromPeer && !target.hasFile && validText(text)) Decision.APPLY else Decision.IGNORE
            ContentKind.DELETE -> if (target.fromPeer && text.isEmpty()) Decision.APPLY else Decision.IGNORE
            // Only about a file this phone sent: the other phone can't mark its own messages.
            ContentKind.PLAYED -> if (!target.fromPeer && target.hasFile && text.isEmpty()) Decision.APPLY else Decision.IGNORE
            // Zone times are about group messages, placed by ChatContent with its own checks.
            ContentKind.TIMER, ContentKind.ZONE_TIME, null -> Decision.IGNORE
        }
    }
}

/**
 * WESH Zones: history for members who join late. Each member hands the newcomer only their own
 * earlier zone messages, so who wrote each one rests on the session as always; then the author tells
 * the time it was written, and the newcomer places it there. Nothing passes through other members.
 */
object ZoneHistory {
    const val MAX_MESSAGES = 50
    const val WINDOW_MS = 30L * 24 * 60 * 60 * 1000
    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    fun encode(group: String, time: Long) = "$group $time"

    fun decode(text: String): Pair<String, Long>? {
        val parts = text.split(' ')
        if (parts.size != 2 || !uuid.matches(parts[0])) return null
        val time = parts[1].toLongOrNull()?.takeIf { it >= 0 && parts[1] == it.toString() } ?: return null
        return parts[0] to time
    }

    /** The time to show: the author's, when it is earlier than the arrival here; otherwise keep the arrival. */
    fun placedAt(claimed: Long, arrived: Long): Long? = if (claimed in 0 until arrived) claimed else null
}
