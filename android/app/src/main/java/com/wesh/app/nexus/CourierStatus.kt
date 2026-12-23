package com.wesh.app.nexus

/**
 * Courier 2.0 (WESH NEXT Block B): the state a person sees under each message they sent.
 *
 * Only an authenticated receipt from the recipient makes a message [DELIVERED]. A copy handed to
 * an intermediary is [IN_TRANSIT] and nothing more, however many intermediaries hold one.
 * Unconfirmed messages stop travelling after [TTL_MS] and show as [EXPIRED].
 * "Leído" is not offered: WESH has no read receipts yet, and they will need consent.
 */
enum class CourierStatus(val code: String) {
    SAVED("saved"),
    SEARCHING("searching"),
    IN_TRANSIT("in_transit"),
    DELIVERED("delivered"),
    EXPIRED("expired"),
    NOT_DELIVERED("not_delivered");

    companion object {
        /** Same lifetime as a relay envelope, so a copy never outlives the original. */
        const val TTL_MS = 7L * 24 * 60 * 60 * 1000

        fun expired(sentAt: Long, now: Long): Boolean = now - sentAt >= TTL_MS

        /**
         * @param carriers intermediaries that confirmed holding a sealed copy (never the recipient).
         * @param searching true while WESH is actively looking for people (radar or Always On).
         * @param recipientBlocked the person blocked the recipient after sending.
         */
        fun of(
            delivered: Boolean,
            sentAt: Long,
            now: Long,
            carriers: Int,
            searching: Boolean,
            recipientBlocked: Boolean,
        ): CourierStatus = when {
            delivered -> DELIVERED
            recipientBlocked -> NOT_DELIVERED
            expired(sentAt, now) -> EXPIRED
            carriers > 0 -> IN_TRANSIT
            searching -> SEARCHING
            else -> SAVED
        }
    }
}
