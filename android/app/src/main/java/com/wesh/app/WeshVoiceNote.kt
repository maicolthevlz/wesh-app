package com.wesh.app

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import java.io.File

/**
 * WESH voice notes (Block C): records AAC in an MP4 container, mono at 32 kbit/s, so a minute is
 * about 240 KB and fits a Bluetooth link. Recording only runs while the person holds it open in the
 * app; it stops and is discarded if the app leaves the screen.
 */
internal class WeshVoiceNote(private val context: Context) {
    companion object {
        const val MAX_MS = 5 * 60_000
        const val MIN_MS = 800L
        const val MIME = "audio/mp4"
    }

    class Recording(val peer: String, val file: File, val startedAt: Long)

    private var recorder: MediaRecorder? = null
    @Volatile private var limitReached = false
    var current: Recording? = null
        private set

    fun start(peer: String): Recording {
        check(current == null) { "Ya estás grabando." }
        val folder = File(context.cacheDir, "voice").apply { mkdirs() }
        val file = File(folder, java.util.UUID.randomUUID().toString() + ".m4a")
        @Suppress("DEPRECATION")
        val next = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
        try {
            next.setAudioSource(MediaRecorder.AudioSource.MIC)
            next.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            next.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            next.setAudioChannels(1)
            next.setAudioSamplingRate(32_000)
            next.setAudioEncodingBitRate(32_000)
            next.setMaxDuration(MAX_MS)
            next.setOutputFile(file.absolutePath)
            // At five minutes Android stops the recorder by itself; the file is complete and is kept.
            limitReached = false
            next.setOnInfoListener { _, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) limitReached = true
            }
            next.prepare()
            next.start()
        } catch (error: Exception) {
            next.release()
            file.delete()
            throw error
        }
        recorder = next
        return Recording(peer, file, SystemClock.elapsedRealtime()).also { current = it }
    }

    /** Stops recording. Returns the file and its length, or null if it was too short to keep. */
    fun stop(): Pair<Recording, Long>? {
        val recording = current ?: return null
        val active = recorder
        current = null
        recorder = null
        val length = (SystemClock.elapsedRealtime() - recording.startedAt).coerceAtMost(MAX_MS.toLong())
        val finished = runCatching { active?.stop() }.isSuccess || limitReached
        active?.release()
        if (!finished || length < MIN_MS || recording.file.length() == 0L) {
            recording.file.delete()
            return null
        }
        return recording to length
    }

    fun discard() {
        stop()?.first?.file?.delete()
    }
}
