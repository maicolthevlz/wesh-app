package com.wesh.app

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import java.io.File

/**
 * Plays chat audio and voice notes inside WESH, one at a time, like a messenger does. The decrypted
 * copy lives only in the app's cache while it plays and is deleted when playback ends or stops.
 * Every method runs on the main thread.
 */
internal class WeshAudioPlayer(private val onChange: (Status) -> Unit) {
    data class Status(val messageId: String, val playing: Boolean, val positionMs: Int, val durationMs: Int,
        val ended: Boolean, val once: Boolean, val speed: Float)

    private val main = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var file: File? = null
    private var messageId = ""
    private var once = false
    private var speed = 1f
    private val tick = object : Runnable {
        override fun run() {
            report(false)
            if (player?.isPlaying == true) main.postDelayed(this, 250)
        }
    }

    val current: String get() = messageId

    /** Starts [source] for [id]; [source] is deleted when this playback is over. */
    fun play(id: String, source: File, once: Boolean, speed: Float = 1f) {
        stop()
        val next = MediaPlayer()
        try {
            next.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            next.setDataSource(source.absolutePath)
            next.prepare()
        } catch (error: Exception) {
            next.release()
            source.delete()
            throw error
        }
        player = next
        file = source
        messageId = id
        this.once = once
        this.speed = speed
        next.setOnCompletionListener { finish() }
        next.setOnErrorListener { _, _, _ -> finish(); true }
        next.start()
        applySpeed(next)
        main.post(tick)
    }

    /** 1x, 1.5x or 2x, kept for the next audio too. Changing it never starts a paused audio. */
    fun setSpeed(value: Float) {
        speed = value.coerceIn(0.5f, 2f)
        player?.let(::applySpeed)
        report(false)
    }

    private fun applySpeed(target: MediaPlayer) {
        val wasPlaying = target.isPlaying
        runCatching { target.playbackParams = target.playbackParams.setSpeed(speed) }
        if (!wasPlaying && target.isPlaying) target.pause()
    }

    /** Pauses or resumes the current audio. Returns false when nothing is loaded for [id]. */
    fun toggle(id: String): Boolean {
        val active = player?.takeIf { id == messageId } ?: return false
        if (active.isPlaying) active.pause() else { active.start(); main.post(tick) }
        report(false)
        return true
    }

    fun seek(id: String, positionMs: Int): Boolean {
        val active = player?.takeIf { id == messageId } ?: return false
        active.seekTo(positionMs.coerceIn(0, active.duration.coerceAtLeast(0)))
        report(false)
        return true
    }

    fun pause() {
        player?.takeIf { it.isPlaying }?.pause()
        if (player != null) report(false)
    }

    /** Ends playback and deletes the decrypted copy. A once-only note can't be resumed afterwards. */
    fun stop() {
        if (player == null) return
        finish()
    }

    private fun finish() {
        main.removeCallbacks(tick)
        val active = player ?: return
        report(true)
        player = null
        runCatching { active.stop() }
        active.release()
        file?.delete()
        file = null
        messageId = ""
    }

    private fun report(ended: Boolean) {
        val active = player ?: return
        val duration = runCatching { active.duration }.getOrDefault(0).coerceAtLeast(0)
        val position = if (ended) duration else runCatching { active.currentPosition }.getOrDefault(0)
        onChange(Status(messageId, !ended && active.isPlaying, position, duration, ended, once, speed))
    }
}
