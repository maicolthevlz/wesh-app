package com.wesh.app.nexus

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class RadioFramesTest {
    private val envelope = byteArrayOf(3) + ByteArray(512) { (it % 256).toByte() }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    @Test fun matchesThePythonBridgeByteForByte() {
        // Vector produced by native/lora/wesh_radio.py for the same envelope.
        val packets = RadioFrames.split(envelope)
        assertEquals(listOf(163, 163, 163, 116), packets.map { it.size })
        assertEquals("5752317dab3e4da765f2021b45d589a42bc21d00000004", hex(packets[0].copyOf(23)))
        val all = packets.fold(ByteArray(0)) { acc, p -> acc + p }
        assertEquals("edca7d60ffc85f3a5425a666617be633d67a2dcd0b5b75e7bbe9d5af5e708975",
            hex(MessageDigest.getInstance("SHA-256").digest(all)))
    }

    @Test fun reassemblesOutOfOrderWithDuplicates() {
        val receiver = RadioReassembler({ 0L })
        val packets = RadioFrames.split(envelope)
        assertNull(receiver.receive(packets[3]))
        assertNull(receiver.receive(packets[1]))
        assertNull(receiver.receive(packets[1]))
        assertNull(receiver.receive(packets[0]))
        assertArrayEquals(envelope, receiver.receive(packets[2]))
        assertEquals(0, receiver.inFlight)
    }

    @Test fun rejectsCorruptionAndMalformedPackets() {
        val receiver = RadioReassembler({ 0L })
        val packets = RadioFrames.split(envelope).map { it.copyOf() }
        packets[2][40] = (packets[2][40] + 1).toByte()
        var result: ByteArray? = null
        packets.forEach { result = receiver.receive(it) ?: result }
        assertNull(result)
        assertNull(receiver.receive(ByteArray(10)))
        assertNull(receiver.receive(ByteArray(164)))
        val wrongMagic = RadioFrames.split(envelope)[0].also { it[0] = 'X'.code.toByte() }
        assertNull(receiver.receive(wrongMagic))
        val shortMiddle = RadioFrames.split(envelope)[0].copyOf(100)
        assertNull(receiver.receive(shortMiddle))
    }

    @Test fun boundsPendingEnvelopesAndExpiresThem() {
        var now = 0L
        val receiver = RadioReassembler({ now })
        repeat(20) { i -> receiver.receive(RadioFrames.split(byteArrayOf(1) + ByteArray(300) { i.toByte() })[0]) }
        assertEquals(16, receiver.inFlight)
        now = 3_600_000
        receiver.receive(RadioFrames.split(envelope)[0])
        assertEquals(1, receiver.inFlight)
    }

    @Test fun refusesEnvelopesOutsideLimits() {
        assertTrue(runCatching { RadioFrames.split(byteArrayOf(9, 1)) }.isFailure)
        assertTrue(runCatching { RadioFrames.split(byteArrayOf(1)) }.isFailure)
        assertTrue(runCatching { RadioFrames.split(ByteArray(RadioFrames.MAX_BYTES + 1)) }.isFailure)
        assertEquals(RadioFrames.MAX_CHUNKS, RadioFrames.split(ByteArray(RadioFrames.MAX_BYTES)).size)
    }
}
