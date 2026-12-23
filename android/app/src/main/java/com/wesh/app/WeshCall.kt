package com.wesh.app

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.SystemClock
import com.wesh.app.nexus.CallPhase
import com.wesh.app.nexus.CallRules
import com.wesh.app.nexus.CallSignalKind
import com.wesh.app.nexus.CallState
import com.wesh.app.nexus.CallStep
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * WESH Live on the phone: a voice or video call with one verified contact over the open wesh/2
 * session (WESH NEXT Block C). The microphone is only opened after the person started or accepted
 * the call, and it closes when the call ends or audio stops arriving; with WESH behind other apps the
 * call goes on under [WeshCallService]. The camera only runs while the person turned it on and WESH
 * is on screen. Audio and video are never stored. Calls need a Wi-Fi link: Bluetooth Low Energy is
 * too slow for them.
 */
internal object WeshCall {
    /** Set by the chat plugin: the call state and whether this phone's microphone is muted. */
    @Volatile var listener: ((CallState, Boolean) -> Unit)? = null

    private var state = CallState()
    @Volatile private var muted = false
    @Volatile private var running = false
    private var recorder: AudioRecord? = null
    private var track: AudioTrack? = null
    private var audioManager: AudioManager? = null
    private var previousMode = AudioManager.MODE_NORMAL
    private val playback = LinkedBlockingQueue<ByteArray>(12)
    private val clock = Executors.newSingleThreadScheduledExecutor()
    private var ticker: ScheduledFuture<*>? = null
    @Volatile private var app: Context? = null

    /** Set by the chat plugin: a video frame ("peer" or "self"), or null when that side's video stopped. */
    @Volatile var videoListener: ((String, ByteArray?, Int) -> Unit)? = null

    /** What the video of the current call looks like. */
    data class Video(val possible: Boolean, val mine: Boolean, val theirs: Boolean, val front: Boolean)

    /** The other phone said it can show video in this call. */
    @Volatile private var peerSees = false
    @Volatile private var peerCamera = false
    @Volatile private var camera: WeshCallCamera? = null
    @Volatile private var front = true
    private var videoSequence = 0
    private val videoOut = Executors.newSingleThreadExecutor()
    private val videoBusy = java.util.concurrent.atomic.AtomicBoolean(false)

    fun video() = Video(peerSees, camera != null, peerCamera, front)

    /** The other phone decodes Opus in this call; then this phone sends Opus too, if it can. */
    @Volatile private var peerOpus = false
    /** The call runs over Bluetooth: only Opus audio goes out, and no video. */
    @Volatile private var bluetooth = false
    private var decoder: WeshOpus.Decoder? = null
    private val decoderLock = Any()

    /** "opus" or "pcm": how this phone's voice travels now; "waiting" over Bluetooth until Opus is agreed. */
    fun codec(): String = when {
        peerOpus && WeshOpus.available -> "opus"
        bluetooth -> "waiting"
        else -> "pcm"
    }

    fun overBluetooth() = bluetooth

    /** Signals sent once the call is active: what this phone can receive. */
    private fun announce(peer: String, id: String) {
        bluetooth = engines().any { it.callOverBluetooth(peer) }
        if (WeshOpus.available) send(peer, WeshPacket.CallSignal(id, CallSignalKind.OPUS_READY.code))
        // Video does not fit over Bluetooth: the other phone is never invited to send it there.
        if (!bluetooth) send(peer, WeshPacket.CallSignal(id, CallSignalKind.VIDEO_READY.code))
    }

    private fun aliasOf(context: Context, peer: String): String = runCatching {
        ChatStore(context.applicationContext).use { store -> store.contacts().firstOrNull { it.fingerprint == peer }?.alias }
    }.getOrNull().orEmpty()

    private fun engines() = listOfNotNull(WeshNexus.appEngine, WeshNexus.serviceEngine).distinct()
    private fun send(peer: String, packet: WeshPacket) = engines().any { it.callSend(peer, packet) }
    private fun now() = SystemClock.elapsedRealtime()

    fun state(): CallState = synchronized(this) { state }
    fun muted() = muted
    fun canCall(peer: String) = engines().any { it.canCall(peer) }

    /** Starts a call to [peer]. Returns a message for the person when it cannot start. */
    fun call(context: Context, peer: String): String? {
        val id = UUID.randomUUID().toString()
        app = context.applicationContext
        synchronized(this) {
            if (state.phase != CallPhase.IDLE) return "Ya hay una llamada en curso."
            if (!canCall(peer)) return "Para llamar necesitas estar conectado por Wi-Fi con tu contacto."
            state = CallRules.start(state, peer, id, now()) ?: return "Ya hay una llamada en curso."
            if (!send(peer, WeshPacket.CallSignal(id, CallSignalKind.OFFER.code))) {
                state = CallState(reason = "No se pudo llamar. Revisa la conexión con tu contacto.")
                publish()
                return state.reason
            }
            muted = false
            ensureTicker(context)
        }
        // Placed with WESH on screen: from here on the call may go on in the background.
        WeshCallService.start(context, aliasOf(context, peer))
        publish()
        return null
    }

    fun accept(context: Context): String? {
        app = context.applicationContext
        synchronized(this) {
            val next = CallRules.accept(state, now()) ?: return "La llamada ya no está."
            if (!send(next.peer!!, WeshPacket.CallSignal(next.id!!, CallSignalKind.ACCEPT.code))) {
                state = CallState(reason = "Se perdió la conexión con tu contacto.")
                publish()
                return state.reason
            }
            state = next
            muted = false
            WeshCallService.start(context, aliasOf(context, next.peer!!))
            announce(next.peer!!, next.id!!)
            startAudio(context)
        }
        publish()
        return null
    }

    /** Ends or declines the call from this phone. [reason] replaces the usual words, if given. */
    fun hangup(reason: String? = null) {
        synchronized(this) {
            if (state.phase == CallPhase.IDLE) return
            val before = state
            val step = CallRules.hangup(state)
            step.reply?.let { send(before.peer!!, WeshPacket.CallSignal(before.id!!, it.code)) }
            state = if (reason != null) step.state.copy(reason = reason) else step.state
            stopAudio()
        }
        publish()
    }

    fun setMuted(on: Boolean) {
        muted = on
        publish()
    }

    fun onSignal(context: Context, store: ChatStore, peer: String, packet: WeshPacket.CallSignal) {
        val kind = CallSignalKind.of(packet.kind)
        val known = runCatching { store.contacts().firstOrNull { it.fingerprint == peer } }.getOrNull()
        if (known == null || known.blocked) {
            if (kind == CallSignalKind.OFFER) send(peer, WeshPacket.CallSignal(packet.call, CallSignalKind.BUSY.code))
            return
        }
        app = context.applicationContext
        synchronized(this) {
            // With WESH closed, the call rings as a full-screen notice (when the session is kept by Always On).
            // Without notices allowed, the caller hears "busy" and this phone keeps a missed-call notice.
            if (kind == CallSignalKind.OFFER && state.phase == CallPhase.IDLE && !WeshMessageNotifier.foreground &&
                !WeshCallNotices.ring(context, known.alias)) {
                send(peer, WeshPacket.CallSignal(packet.call, CallSignalKind.BUSY.code))
                runCatching { WeshMessageNotifier.missedCall(context, store, peer) }
                return
            }
            if (kind == CallSignalKind.VIDEO_READY || kind == CallSignalKind.VIDEO_OFF || kind == CallSignalKind.OPUS_READY) {
                if (state.phase != CallPhase.ACTIVE || state.peer != peer || state.id != packet.call) return
                when (kind) {
                    CallSignalKind.VIDEO_READY -> if (!bluetooth) peerSees = true
                    CallSignalKind.OPUS_READY -> peerOpus = true
                    else -> peerCamera = false
                }
                if (kind == CallSignalKind.VIDEO_OFF) videoListener?.invoke("peer", null, 0)
            } else {
                val before = state
                val step = CallRules.onSignal(state, peer, packet.call, kind, now())
                step.reply?.let { send(peer, WeshPacket.CallSignal(packet.call, it.code)) }
                if (step.state == before) return
                state = step.state
                if (before.phase == CallPhase.CALLING && state.phase == CallPhase.ACTIVE) {
                    announce(peer, packet.call)
                    startAudio(context)
                }
                if (state.phase == CallPhase.IDLE) stopAudio()
                if (state.phase == CallPhase.RINGING) ensureTicker(context)
            }
        }
        publish()
    }

    /** A video frame from the other phone, shown only inside the active call it belongs to. */
    fun onVideo(peer: String, packet: WeshPacket.CallVideo) {
        val first: Boolean
        synchronized(this) {
            if (!CallRules.acceptsVideo(state, peer, packet.call, packet.jpeg.size, packet.turns)) return
            first = !peerCamera
            peerCamera = true
        }
        if (first) publish()
        videoListener?.invoke("peer", packet.jpeg, packet.turns)
    }

    /**
     * Turns this phone's camera on or off in the active call. Null when done; otherwise why not.
     * Needs the camera permission, asked by the plugin first.
     */
    fun setCamera(context: Context, on: Boolean, useFront: Boolean = front): String? {
        val (peer, id) = synchronized(this) {
            if (state.phase != CallPhase.ACTIVE) return "La videollamada empieza cuando la llamada está en curso."
            state.peer!! to state.id!!
        }
        if (!on) {
            stopCamera(peer, id)
            publish()
            return null
        }
        if (!peerSees) return "El otro teléfono tiene una versión de WESH sin videollamadas."
        if (camera != null && useFront == front) return null
        camera?.stop()
        camera = null
        front = useFront
        val next = WeshCallCamera(context, useFront, { jpeg, turns -> sendFrame(peer, id, jpeg, turns) }) { reason ->
            synchronized(this) { if (camera != null) camera = null }
            send(peer, WeshPacket.CallSignal(id, CallSignalKind.VIDEO_OFF.code))
            videoListener?.invoke("self", null, 0)
            lastCameraProblem = reason
            publish()
        }
        next.start()?.let { return it }
        camera = next
        publish()
        return null
    }

    /** Why the camera stopped on its own, for the plugin to show once. */
    @Volatile var lastCameraProblem: String? = null

    /** WESH left the screen: the camera stops (Android does not lend it to apps behind others), the call goes on. */
    fun pauseCamera() {
        val (peer, id) = synchronized(this) { (state.peer ?: return) to (state.id ?: return) }
        if (camera == null) return
        stopCamera(peer, id)
        publish()
    }

    private fun stopCamera(peer: String, id: String) {
        val running = camera ?: return
        camera = null
        running.stop()
        send(peer, WeshPacket.CallSignal(id, CallSignalKind.VIDEO_OFF.code))
        videoListener?.invoke("self", null, 0)
    }

    /** Sends one frame unless the previous one is still going out: a slow link drops frames, not audio. */
    private fun sendFrame(peer: String, id: String, jpeg: ByteArray, turns: Int) {
        videoListener?.invoke("self", jpeg, turns)
        if (!peerSees || !videoBusy.compareAndSet(false, true)) return
        val sequence = videoSequence++ and 0xFFFF
        videoOut.execute {
            try {
                synchronized(this) { if (state.phase != CallPhase.ACTIVE || state.id != id) return@execute }
                send(peer, WeshPacket.CallVideo(id, sequence, turns, jpeg))
            } finally {
                videoBusy.set(false)
            }
        }
    }

    fun onAudio(peer: String, packet: WeshPacket.CallAudio) {
        synchronized(this) {
            if (!CallRules.acceptsAudio(state, peer, packet.call, packet.pcm.size)) return
            state = state.copy(lastAudio = now())
        }
        // A slow phone drops the oldest audio rather than falling behind.
        while (!playback.offer(packet.pcm)) playback.poll()
    }

    /** Opus frames from the other phone, decoded to the same playback as raw audio. */
    fun onOpus(peer: String, packet: WeshPacket.CallOpus) {
        synchronized(this) {
            if (!CallRules.acceptsOpus(state, peer, packet.call, packet.frames)) return
            state = state.copy(lastAudio = now())
        }
        val pcm = synchronized(decoderLock) {
            if (!running) return
            val codec = decoder ?: runCatching { WeshOpus.Decoder() }.getOrNull()?.also { decoder = it } ?: return
            val out = java.io.ByteArrayOutputStream()
            packet.frames.forEach { frame -> runCatching { out.write(codec.decode(frame)) } }
            out.toByteArray()
        }
        if (pcm.isEmpty()) return
        while (!playback.offer(pcm)) playback.poll()
    }

    private fun ensureTicker(context: Context) {
        if (ticker?.isDone == false) return
        val app = context.applicationContext
        ticker = clock.scheduleWithFixedDelay({ tick(app) }, 1, 1, TimeUnit.SECONDS)
    }

    private fun tick(context: Context) {
        var changed = false
        synchronized(this) {
            val before = state
            val tooSlow = state.phase == CallPhase.ACTIVE && CallRules.bluetoothTooSlow(bluetooth, peerOpus, state.since, now())
            val step: CallStep = if (tooSlow) CallRules.hangup(state).let {
                it.copy(state = it.state.copy(reason = "Para llamar por Bluetooth, el otro teléfono necesita una versión más nueva de WESH."))
            } else CallRules.tick(state, now())
            if (step.state != before) {
                step.reply?.let { send(before.peer!!, WeshPacket.CallSignal(before.id!!, it.code)) }
                if (before.phase == CallPhase.RINGING) runCatching { ChatStore(context).use { WeshMessageNotifier.missedCall(context, it, before.peer!!) } }
                state = step.state
                stopAudio()
                changed = true
            }
            if (state.phase == CallPhase.IDLE) ticker?.cancel(false)
        }
        if (changed) publish()
    }

    @SuppressLint("MissingPermission")
    private fun startAudio(context: Context) {
        if (running) return
        val call = state.id ?: return
        val peer = state.peer ?: return
        val app = context.applicationContext
        val manager = app.getSystemService(AudioManager::class.java)
        audioManager = manager
        previousMode = manager?.mode ?: AudioManager.MODE_NORMAL
        manager?.mode = AudioManager.MODE_IN_COMMUNICATION
        val inSize = maxOf(AudioRecord.getMinBufferSize(CallRules.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT),
            CallRules.FRAME_BYTES * 4)
        val outSize = maxOf(AudioTrack.getMinBufferSize(CallRules.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT),
            CallRules.FRAME_BYTES * 4)
        val input = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, CallRules.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, inSize)
        val output = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(CallRules.SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(outSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        recorder = input
        track = output
        playback.clear()
        running = true
        input.startRecording()
        output.play()
        Thread({
            val frame = ByteArray(CallRules.FRAME_BYTES)
            var sequence = 0
            var encoder: WeshOpus.Encoder? = null
            while (running) {
                var read = 0
                while (running && read < frame.size) {
                    val got = input.read(frame, read, frame.size - read)
                    if (got <= 0) break
                    read += got
                }
                if (!running || read < frame.size) break
                // Muted: silence still goes out, so the other phone knows the call is alive.
                val pcm = if (muted) ByteArray(frame.size) else frame.copyOf()
                if (peerOpus && WeshOpus.available) {
                    // 40 ms in, two 20 ms Opus frames out: about 2 KB/s, small enough for Bluetooth.
                    val codec = encoder ?: runCatching { WeshOpus.Encoder() }.getOrNull()?.also { encoder = it }
                    val frames = codec?.let { runCatching { it.encode(pcm) }.getOrDefault(emptyList()) }.orEmpty()
                    frames.chunked(CallRules.MAX_OPUS_FRAMES).forEach { group ->
                        send(peer, WeshPacket.CallOpus(call, sequence, group))
                        sequence = (sequence + 1) and 0xFFFF
                    }
                    if (codec == null && !bluetooth) send(peer, WeshPacket.CallAudio(call, sequence, pcm))
                } else if (!bluetooth) {
                    send(peer, WeshPacket.CallAudio(call, sequence, pcm))
                    sequence = (sequence + 1) and 0xFFFF
                }
            }
            encoder?.close()
        }, "wesh-call-capture").start()
        Thread({
            while (running) {
                val pcm = playback.poll(200, TimeUnit.MILLISECONDS) ?: continue
                if (running) output.write(pcm, 0, pcm.size)
            }
        }, "wesh-call-playback").start()
    }

    private fun stopAudio() {
        camera?.let { it.stop(); videoListener?.invoke("self", null, 0) }
        camera = null
        if (peerCamera) videoListener?.invoke("peer", null, 0)
        peerSees = false
        peerCamera = false
        front = true
        peerOpus = false
        bluetooth = false
        if (!running && recorder == null) return
        running = false
        synchronized(decoderLock) { decoder?.close(); decoder = null }
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        runCatching { track?.stop() }
        runCatching { track?.release() }
        recorder = null
        track = null
        playback.clear()
        runCatching { audioManager?.mode = previousMode }
        audioManager = null
        muted = false
    }

    private fun publish() {
        val snapshot = state()
        app?.let { context ->
            if (snapshot.phase != CallPhase.RINGING) WeshCallNotices.stopRinging(context)
            if (snapshot.phase == CallPhase.IDLE) WeshCallService.stop(context)
        }
        listener?.invoke(snapshot, muted)
    }
}
