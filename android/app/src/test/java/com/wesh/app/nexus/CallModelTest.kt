package com.wesh.app.nexus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallModelTest {
    private val ana = "a".repeat(64)
    private val beto = "b".repeat(64)
    private val id = "00000000-0000-4000-8000-000000000001"
    private val other = "00000000-0000-4000-8000-000000000002"

    @Test fun aCallIsOnlyActiveAfterTheOtherPhoneAccepts() {
        val calling = CallRules.start(CallState(), beto, id, 0)!!
        assertEquals(CallPhase.CALLING, calling.phase)
        assertFalse(CallRules.acceptsAudio(calling, beto, id, CallRules.FRAME_BYTES))
        // An accept for another call or from another person changes nothing.
        assertEquals(CallPhase.CALLING, CallRules.onSignal(calling, ana, id, CallSignalKind.ACCEPT, 1).state.phase)
        assertEquals(CallPhase.CALLING, CallRules.onSignal(calling, beto, other, CallSignalKind.ACCEPT, 1).state.phase)
        val active = CallRules.onSignal(calling, beto, id, CallSignalKind.ACCEPT, 2).state
        assertEquals(CallPhase.ACTIVE, active.phase)
        assertTrue(CallRules.acceptsAudio(active, beto, id, CallRules.FRAME_BYTES))
        assertFalse(CallRules.acceptsAudio(active, beto, id, CallRules.MAX_AUDIO + 2))
        assertFalse(CallRules.acceptsAudio(active, beto, id, 3))
        assertNull(CallRules.start(active, ana, other, 3))
    }

    @Test fun aSecondCallerHearsBusyAndRingingEndsOnItsOwn() {
        val ringing = CallRules.onSignal(CallState(), ana, id, CallSignalKind.OFFER, 0).state
        assertEquals(CallPhase.RINGING, ringing.phase)
        val second = CallRules.onSignal(ringing, beto, other, CallSignalKind.OFFER, 1)
        assertEquals(CallSignalKind.BUSY, second.reply)
        assertEquals(ringing, second.state)
        assertEquals(ringing, CallRules.onSignal(ringing, ana, id, CallSignalKind.OFFER, 2).state)
        val missed = CallRules.tick(ringing, CallRules.RING_MS)
        assertEquals(CallPhase.IDLE, missed.state.phase)
        assertEquals(CallSignalKind.DECLINE, missed.reply)
    }

    @Test fun hangingUpAndSilenceEndTheCall() {
        val ringing = CallRules.onSignal(CallState(), ana, id, CallSignalKind.OFFER, 0).state
        assertEquals(CallSignalKind.DECLINE, CallRules.hangup(ringing).reply)
        val active = CallRules.accept(ringing, 5)!!
        assertEquals(CallSignalKind.END, CallRules.hangup(active).reply)
        assertEquals(CallPhase.ACTIVE, CallRules.tick(active, 5 + CallRules.SILENCE_MS - 1).state.phase)
        val lost = CallRules.tick(active, 5 + CallRules.SILENCE_MS)
        assertEquals(CallPhase.IDLE, lost.state.phase)
        assertEquals(CallSignalKind.END, lost.reply)
        assertEquals(CallPhase.IDLE, CallRules.onSignal(active, ana, id, CallSignalKind.END, 6).state.phase)
        assertEquals(CallPhase.ACTIVE, CallRules.onSignal(active, ana, other, CallSignalKind.END, 6).state.phase)
        assertEquals(CallPhase.ACTIVE, CallRules.onSignal(active, ana, id, null, 6).state.phase)
    }

    @Test fun videoSignalsNeverChangeTheCallAndFramesNeedTheActiveCall() {
        val ringing = CallRules.onSignal(CallState(), ana, id, CallSignalKind.OFFER, 0).state
        assertEquals(ringing, CallRules.onSignal(ringing, ana, id, CallSignalKind.VIDEO_READY, 1).state)
        assertFalse(CallRules.acceptsVideo(ringing, ana, id, 5_000, 1))
        val active = CallRules.accept(ringing, 2)!!
        assertEquals(active, CallRules.onSignal(active, ana, id, CallSignalKind.VIDEO_OFF, 3).state)
        assertEquals(CallSignalKind.VIDEO_READY, CallSignalKind.of(6))
        assertTrue(CallRules.acceptsVideo(active, ana, id, 5_000, 3))
        assertFalse(CallRules.acceptsVideo(active, beto, id, 5_000, 0))
        assertFalse(CallRules.acceptsVideo(active, ana, other, 5_000, 0))
        assertFalse(CallRules.acceptsVideo(active, ana, id, CallRules.MAX_VIDEO + 1, 0))
        assertFalse(CallRules.acceptsVideo(active, ana, id, 5_000, 4))
    }

    @Test fun bluetoothCallsNeedOpusAndOpusFramesNeedTheActiveCall() {
        val active = CallRules.accept(CallRules.onSignal(CallState(), ana, id, CallSignalKind.OFFER, 0).state, 10)!!
        assertEquals(active, CallRules.onSignal(active, ana, id, CallSignalKind.OPUS_READY, 11).state)
        assertTrue(CallRules.acceptsOpus(active, ana, id, listOf(ByteArray(50), ByteArray(50))))
        assertFalse(CallRules.acceptsOpus(active, ana, id, emptyList()))
        assertFalse(CallRules.acceptsOpus(active, beto, id, listOf(ByteArray(50))))
        assertFalse(CallRules.bluetoothTooSlow(true, false, 10, 10 + CallRules.OPUS_WAIT_MS - 1))
        assertTrue(CallRules.bluetoothTooSlow(true, false, 10, 10 + CallRules.OPUS_WAIT_MS))
        assertFalse(CallRules.bluetoothTooSlow(true, true, 10, 100_000))
        assertFalse(CallRules.bluetoothTooSlow(false, false, 10, 100_000))
        // Opus at 20 kbit/s in packets of two frames: well under what Bluetooth carries.
        assertTrue(CallRules.OPUS_BITRATE / 8 < 4_000)
    }

    @Test fun opusHeaderAndResamplingMatchWhatAndroidExpects() {
        val head = OpusAudio.head()
        assertEquals(19, head.size)
        assertEquals("OpusHead", String(head, 0, 8, Charsets.US_ASCII))
        assertEquals(1, head[9].toInt())
        assertEquals(16_000, java.nio.ByteBuffer.wrap(head, 12, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int)
        val ramp = java.nio.ByteBuffer.allocate(96 * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        repeat(96) { ramp.putShort((it * 30).toShort()) }
        val down = OpusAudio.resample(ramp.array(), 48_000, 16_000)
        assertEquals(32 * 2, down.size)
        val samples = java.nio.ByteBuffer.wrap(down).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        assertEquals(0, samples.get(0).toInt())
        assertEquals(90, samples.get(1).toInt())
        val same = ramp.array()
        assertTrue(OpusAudio.resample(same, 16_000, 16_000) === same)
    }
}
