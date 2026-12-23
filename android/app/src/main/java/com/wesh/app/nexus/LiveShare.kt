package com.wesh.app.nexus

import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * WESH Safe live location: the person shares where they are with chosen contacts for 15, 30 or 60
 * minutes, with an ongoing notice the whole time and a button to stop. Each reading edits the same
 * Safe message; since a message can be edited for 15 minutes only, a new one starts every
 * [ROLLOVER_MS]. When it ends, the last message says so, so nobody mistakes an old place for a live one.
 */
object LiveShare {
    val DURATIONS_MIN = listOf(15, 30, 60)
    const val UPDATE_MS = 60_000L
    const val ROLLOVER_MS = 12L * 60 * 1000
    const val MAX_PEERS = 5

    enum class Step { NEW, EDIT }

    fun durationOk(minutes: Int) = minutes in DURATIONS_MIN

    /** New message or edit of the current one, for a reading taken at [now]. */
    fun step(currentSentAt: Long?, now: Long): Step =
        if (currentSentAt == null || now < currentSentAt || now - currentSentAt >= ROLLOVER_MS) Step.NEW else Step.EDIT

    /** Whether a new reading is due: the first one always, then one a minute. */
    fun due(lastSentAt: Long?, now: Long): Boolean = lastSentAt == null || now - lastSentAt >= UPDATE_MS - 5_000

    fun clock(at: Long, zone: TimeZone = TimeZone.getDefault()): String {
        val calendar = Calendar.getInstance(zone).apply { timeInMillis = at }
        return String.format(Locale.ROOT, "%02d:%02d", calendar.get(Calendar.HOUR_OF_DAY), calendar.get(Calendar.MINUTE))
    }

    /** The note under the header: until when it runs, or that it ended. */
    fun note(until: Long, readingAt: Long, ended: Boolean, zone: TimeZone = TimeZone.getDefault()): String =
        if (ended) "Dejé de compartir mi ubicación. Esta es la última, de las ${clock(readingAt, zone)}."
        else "Comparto dónde estoy hasta las ${clock(until, zone)}. Última lectura: ${clock(readingAt, zone)}."

    fun message(place: SafeLocation, until: Long, readingAt: Long, ended: Boolean, zone: TimeZone = TimeZone.getDefault()): String =
        SafeModel.encode(SafeMessage(SafeKind.LIVE, "", note(until, readingAt, ended, zone), place))
}
