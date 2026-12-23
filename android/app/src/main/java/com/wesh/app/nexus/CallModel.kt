package com.wesh.app.nexus

/**
 * WESH Live 1: one-to-one voice calls over the authenticated wesh/2 session (WESH NEXT Block C).
 * Pure state rules, without audio, so they can be tested on the JVM. A call never adds trust: it
 * only travels inside a session with a verified contact, and it is never shown as connected until
 * the other phone accepted it.
 */
enum class CallPhase { IDLE, CALLING, RINGING, ACTIVE }

enum class CallSignalKind(val code: Int) {
    OFFER(1), ACCEPT(2), DECLINE(3), END(4), BUSY(5),
    /**
     * WESH Live 2: "this phone can show video". Sent once the call is active; a phone only sends
     * [com.wesh.app.WeshPacket.CallVideo] after the other one said so. Older phones ignore the code.
     */
    VIDEO_READY(6),
    /** The camera on the other phone stopped: show the contact without video. */
    VIDEO_OFF(7),
    /**
     * WESH Live 3: "this phone decodes Opus". From then on the other phone may send
     * [com.wesh.app.WeshPacket.CallOpus] (about 2 KB/s) instead of raw audio (32 KB/s), which is what
     * lets a call travel over Bluetooth. Older phones ignore the code and keep raw audio.
     */
    OPUS_READY(8);

    companion object { fun of(code: Int) = values().firstOrNull { it.code == code } }
}

data class CallState(
    val phase: CallPhase = CallPhase.IDLE,
    val peer: String? = null,
    val id: String? = null,
    /** When the current phase started. */
    val since: Long = 0L,
    /** Last audio frame received, while active. */
    val lastAudio: Long = 0L,
    /** Why the last call ended, in words for the person. */
    val reason: String = ""
)

/** What the rules decided about an incoming signal: the new state and, if any, a signal to answer with. */
data class CallStep(val state: CallState, val reply: CallSignalKind? = null)

object CallRules {
    const val RING_MS = 30_000L
    const val SILENCE_MS = 10_000L
    const val SAMPLE_RATE = 16_000
    const val FRAME_MS = 40
    /** 40 ms of 16-bit mono audio at 16 kHz. */
    const val FRAME_BYTES = SAMPLE_RATE / 1000 * FRAME_MS * 2
    /** Largest audio payload accepted, a little over one frame. */
    const val MAX_AUDIO = 1920
    /** One JPEG video frame: small enough for one wesh/2 frame next to the call id. */
    const val MAX_VIDEO = 15_000
    const val MIN_VIDEO = 100
    /** About 8 frames a second: enough to see the person, light on the Wi-Fi and the battery. */
    const val VIDEO_FRAME_MS = 125L
    /** Opus voice: 20 ms frames at 16 kHz, about 20 kbit/s, two frames per packet. */
    const val OPUS_FRAME_MS = 20
    const val OPUS_FRAME_BYTES = SAMPLE_RATE / 1000 * OPUS_FRAME_MS * 2
    const val OPUS_BITRATE = 20_000
    const val OPUS_FRAMES_PER_PACKET = 2
    const val MAX_OPUS_FRAMES = 3
    const val MAX_OPUS_FRAME = 400
    /** Over Bluetooth a call waits this long for the other phone to say it decodes Opus. */
    const val OPUS_WAIT_MS = 3_000L

    fun start(state: CallState, peer: String, id: String, now: Long): CallState? =
        if (state.phase == CallPhase.IDLE) CallState(CallPhase.CALLING, peer, id, now) else null

    fun onSignal(state: CallState, peer: String, id: String, kind: CallSignalKind?, now: Long): CallStep {
        val same = state.peer == peer && state.id == id
        return when (kind) {
            CallSignalKind.OFFER -> when {
                state.phase == CallPhase.IDLE -> CallStep(CallState(CallPhase.RINGING, peer, id, now))
                same -> CallStep(state)
                else -> CallStep(state, CallSignalKind.BUSY)
            }
            CallSignalKind.ACCEPT ->
                if (same && state.phase == CallPhase.CALLING) CallStep(state.copy(phase = CallPhase.ACTIVE, since = now, lastAudio = now))
                else CallStep(state)
            CallSignalKind.DECLINE -> if (same) CallStep(ended("No aceptó la llamada.")) else CallStep(state)
            CallSignalKind.BUSY -> if (same) CallStep(ended("Está en otra llamada o no tiene WESH abierto.")) else CallStep(state)
            CallSignalKind.END -> if (same) CallStep(ended("La llamada terminó.")) else CallStep(state)
            // Video signals never change the call itself.
            CallSignalKind.VIDEO_READY, CallSignalKind.VIDEO_OFF, CallSignalKind.OPUS_READY, null -> CallStep(state)
        }
    }

    fun accept(state: CallState, now: Long): CallState? =
        if (state.phase == CallPhase.RINGING) state.copy(phase = CallPhase.ACTIVE, since = now, lastAudio = now) else null

    /** Ends the call from this phone. The signal to send: decline while ringing, end otherwise. */
    fun hangup(state: CallState): CallStep = when (state.phase) {
        CallPhase.IDLE -> CallStep(state)
        CallPhase.RINGING -> CallStep(ended("Rechazaste la llamada."), CallSignalKind.DECLINE)
        else -> CallStep(ended("Colgaste."), CallSignalKind.END)
    }

    /** Time passing: unanswered calls and calls with no audio for a while end on their own. */
    fun tick(state: CallState, now: Long): CallStep = when {
        state.phase == CallPhase.CALLING && now - state.since >= RING_MS -> CallStep(ended("No respondió."), CallSignalKind.END)
        state.phase == CallPhase.RINGING && now - state.since >= RING_MS -> CallStep(ended("Llamada perdida."), CallSignalKind.DECLINE)
        state.phase == CallPhase.ACTIVE && now - state.lastAudio >= SILENCE_MS ->
            CallStep(ended("Se perdió la conexión con tu contacto."), CallSignalKind.END)
        else -> CallStep(state)
    }

    fun acceptsAudio(state: CallState, peer: String, id: String, size: Int): Boolean =
        state.phase == CallPhase.ACTIVE && state.peer == peer && state.id == id && size in 2..MAX_AUDIO && size % 2 == 0

    /** A video frame is taken only inside the active call it belongs to; [turns] is 0..3 quarter turns. */
    fun acceptsVideo(state: CallState, peer: String, id: String, size: Int, turns: Int): Boolean =
        state.phase == CallPhase.ACTIVE && state.peer == peer && state.id == id && size in MIN_VIDEO..MAX_VIDEO && turns in 0..3

    fun acceptsOpus(state: CallState, peer: String, id: String, frames: List<ByteArray>): Boolean =
        state.phase == CallPhase.ACTIVE && state.peer == peer && state.id == id && frames.size in 1..MAX_OPUS_FRAMES &&
            frames.all { it.size in 1..MAX_OPUS_FRAME }

    /**
     * Whether an active call may go on over this link. Bluetooth only carries compressed audio:
     * after [OPUS_WAIT_MS] without the other phone saying it decodes Opus, the call ends.
     */
    fun bluetoothTooSlow(bluetooth: Boolean, peerOpus: Boolean, activeSince: Long, now: Long): Boolean =
        bluetooth && !peerOpus && now - activeSince >= OPUS_WAIT_MS

    private fun ended(reason: String) = CallState(reason = reason)
}

/** Pure helpers of Opus voice, testable on the JVM. */
object OpusAudio {
    /**
     * The Ogg "OpusHead" identification header (RFC 7845, section 5.1) Android's decoder takes as
     * its first codec-specific buffer: one channel, no pre-skip, [inputRate], no gain, mapping 0.
     */
    fun head(inputRate: Int = CallRules.SAMPLE_RATE): ByteArray {
        val out = java.nio.ByteBuffer.allocate(19).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        out.put("OpusHead".toByteArray(Charsets.US_ASCII))
        out.put(1).put(1).putShort(0).putInt(inputRate).putShort(0).put(0)
        return out.array()
    }

    /** 16-bit little-endian mono PCM from [from] Hz to [to] Hz, by linear interpolation. */
    fun resample(pcm: ByteArray, from: Int, to: Int): ByteArray {
        if (from == to || pcm.size < 4) return pcm
        val input = java.nio.ByteBuffer.wrap(pcm).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val count = input.remaining()
        val outCount = (count.toLong() * to / from).toInt().coerceAtLeast(1)
        val out = java.nio.ByteBuffer.allocate(outCount * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until outCount) {
            val position = i.toDouble() * from / to
            val left = position.toInt().coerceAtMost(count - 1)
            val right = (left + 1).coerceAtMost(count - 1)
            val weight = position - left
            out.putShort((input.get(left) * (1 - weight) + input.get(right) * weight).toInt().toShort())
        }
        return out.array()
    }
}
