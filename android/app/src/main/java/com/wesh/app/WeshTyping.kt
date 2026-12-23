package com.wesh.app

import android.os.SystemClock

/**
 * "Escribiendo…" signals from the other phone. They are never stored: each one lasts [TTL_MS]
 * unless the person keeps typing, so a lost "stopped" signal cannot leave the indicator on.
 */
internal object WeshTyping {
    const val TTL_MS = 6000L

    @Volatile var listener: ((peer: String, active: Boolean) -> Unit)? = null
    private val until = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun received(peer: String, active: Boolean) {
        if (active) until[peer] = SystemClock.elapsedRealtime() + TTL_MS else until.remove(peer)
        listener?.invoke(peer, active)
    }

    fun active(peer: String): Boolean = (until[peer] ?: 0L) > SystemClock.elapsedRealtime()
}
