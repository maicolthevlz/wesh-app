package com.wesh.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.ProtocolException
import java.nio.charset.CharacterCodingException

class WeshWireTest {
    private val messageId = "be2dbc22-ae6d-4053-8b70-e99426ca728c"

    @Test fun framesRoundTripInSequenceIncludingUnicode() {
        val packets = listOf(WeshPacket.Hello("Luna"), WeshPacket.Message(messageId, "¿Qué más? 🌙"),
            WeshPacket.Receipt(messageId), WeshPacket.Heartbeat)
        val bytes = ByteArrayOutputStream()
        val output = DataOutputStream(bytes)
        packets.forEach { WeshWire.write(output, it) }
        val source = ByteArrayInputStream(bytes.toByteArray())
        val fragmented = object : InputStream() {
            override fun read() = source.read()
            override fun read(buffer: ByteArray, offset: Int, length: Int) =
                source.read(buffer, offset, minOf(length, 1))
        }
        val input = DataInputStream(fragmented)
        packets.forEach { assertEquals(it, WeshWire.read(input)) }
        assertThrows(EOFException::class.java) { WeshWire.read(input) }
    }

    @Test fun relayFramesRoundTripAndRejectInvalidHops() {
        val bytes = ByteArrayOutputStream()
        val output = DataOutputStream(bytes)
        WeshWire.write(output, WeshPacket.RelayCard(byteArrayOf(1,2,3), true))
        WeshWire.write(output, WeshPacket.Relay(ByteArray(16384) { 42 }, 4))
        WeshWire.write(output, WeshPacket.RelayAck(messageId))
        val input = input(bytes.toByteArray())
        val card = WeshWire.read(input) as WeshPacket.RelayCard
        org.junit.Assert.assertArrayEquals(byteArrayOf(1,2,3), card.encoded)
        assertEquals(true, card.willing)
        val relay = WeshWire.read(input) as WeshPacket.Relay
        org.junit.Assert.assertArrayEquals(ByteArray(16384) { 42 }, relay.encoded)
        assertEquals(4, relay.remaining)
        assertEquals(WeshPacket.RelayAck(messageId), WeshWire.read(input))
        assertThrows(ProtocolException::class.java) { WeshWire.write(output, WeshPacket.Relay(byteArrayOf(1), 8)) }
    }

    @Test fun rejectsSizesBeforeAllocation() {
        for (length in listOf(-1, 0, 1, Int.MAX_VALUE)) {
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).writeInt(length)
            assertThrows(ProtocolException::class.java) { WeshWire.read(input(bytes.toByteArray())) }
        }
    }

    @Test fun rejectsInvalidVersionTypeAndTrailingBytes() {
        val invalid = listOf(byteArrayOf(2, 4), byteArrayOf(1, 127), byteArrayOf(1, 4, 0))
        invalid.forEach { frame ->
            assertThrows(ProtocolException::class.java) { WeshWire.read(input(lengthPrefixed(frame))) }
        }
    }

    @Test fun rejectsTruncatedFrameAndInvalidUtf8() {
        val malformed = byteArrayOf(1, 1, 0, 1, 0xff.toByte())
        val prefixed = lengthPrefixed(malformed)
        assertThrows(EOFException::class.java) { WeshWire.read(input(prefixed.copyOf(prefixed.size - 1))) }
        assertThrows(CharacterCodingException::class.java) { WeshWire.read(input(prefixed)) }
    }

    @Test fun boundsTextByUtf8Bytes() {
        val allowed = WeshPacket.Message(messageId, "🌙".repeat(1024))
        val bytes = ByteArrayOutputStream()
        WeshWire.write(DataOutputStream(bytes), allowed)
        assertEquals(allowed, WeshWire.read(input(bytes.toByteArray())))
        val oversized = allowed.copy(body = allowed.body + "x")
        assertThrows(ProtocolException::class.java) { WeshWire.write(DataOutputStream(bytes), oversized) }
    }

    private fun input(bytes: ByteArray) = DataInputStream(ByteArrayInputStream(bytes))

    private fun lengthPrefixed(frame: ByteArray): ByteArray = ByteArrayOutputStream().run {
        val data = DataOutputStream(this)
        data.writeInt(frame.size)
        data.write(frame)
        toByteArray()
    }

    @Test fun pairingAndPresenceFramesRoundTripWithFixedSizes() {
        val bytes = ByteArrayOutputStream()
        val output = DataOutputStream(bytes)
        val packets = listOf(WeshPacket.PairCommit(ByteArray(32) { 1 }), WeshPacket.PairNonce(ByteArray(32) { 2 }),
            WeshPacket.PairReveal(ByteArray(32) { 3 }), WeshPacket.PairConfirm(true), WeshPacket.PresenceKey(ByteArray(32) { 4 }))
        packets.forEach { WeshWire.write(output, it) }
        val input = input(bytes.toByteArray())
        org.junit.Assert.assertArrayEquals(ByteArray(32) { 1 }, (WeshWire.read(input) as WeshPacket.PairCommit).commitment)
        org.junit.Assert.assertArrayEquals(ByteArray(32) { 2 }, (WeshWire.read(input) as WeshPacket.PairNonce).nonce)
        org.junit.Assert.assertArrayEquals(ByteArray(32) { 3 }, (WeshWire.read(input) as WeshPacket.PairReveal).nonce)
        assertEquals(WeshPacket.PairConfirm(true), WeshWire.read(input))
        org.junit.Assert.assertArrayEquals(ByteArray(32) { 4 }, (WeshWire.read(input) as WeshPacket.PresenceKey).secret)
        assertThrows(ProtocolException::class.java) { WeshWire.write(output, WeshPacket.PairNonce(ByteArray(31))) }
        assertThrows(ProtocolException::class.java) { WeshWire.read(input(byteArrayOf(0, 0, 0, 3, 1, 11, 2))) }
        assertThrows(ProtocolException::class.java) { WeshWire.read(input(byteArrayOf(0, 0, 0, 4, 1, 8, 1, 2))) }
    }

    @Test fun meshFramesRoundTrip() {
        val a = "a".repeat(64)
        val b = "0123456789abcdef".repeat(4)
        val packets = listOf(
            WeshPacket.MeshQuery(listOf(a, b)),
            WeshPacket.MeshVector(mapOf(a to 0, b to 255)),
            WeshPacket.MeshQuery(emptyList()),
        )
        val bytes = ByteArrayOutputStream()
        val output = DataOutputStream(bytes)
        packets.forEach { WeshWire.write(output, it) }
        WeshWire.write(output, WeshPacket.MeshRelay(byteArrayOf(9, 8, 7), 3, 6))
        val input = DataInputStream(ByteArrayInputStream(bytes.toByteArray()))
        packets.forEach { assertEquals(it, WeshWire.read(input)) }
        val relay = WeshWire.read(input) as WeshPacket.MeshRelay
        assertEquals(listOf(9, 8, 7), relay.encoded.map { it.toInt() })
        assertEquals(3 to 6, relay.remaining to relay.copies)
    }

    @Test fun meshFramesRejectOversizedOrMalformedContent() {
        val sink = DataOutputStream(ByteArrayOutputStream())
        val many = (0 until 33).map { "%064x".format(it) }
        assertThrows(ProtocolException::class.java) { WeshWire.write(sink, WeshPacket.MeshQuery(many)) }
        assertThrows(ProtocolException::class.java) { WeshWire.write(sink, WeshPacket.MeshQuery(listOf("A".repeat(64)))) }
        assertThrows(ProtocolException::class.java) { WeshWire.write(sink, WeshPacket.MeshVector(mapOf("a".repeat(64) to 256))) }
        assertThrows(ProtocolException::class.java) { WeshWire.write(sink, WeshPacket.MeshRelay(byteArrayOf(1), 3, 0)) }
        assertThrows(ProtocolException::class.java) { WeshWire.write(sink, WeshPacket.MeshRelay(byteArrayOf(1), 3, 17)) }
        // A count above the limit is refused on read, before any fingerprint is parsed.
        val frame = byteArrayOf(1, 13, 33)
        val raw = ByteArrayOutputStream().also { DataOutputStream(it).apply { writeInt(frame.size); write(frame) } }
        assertThrows(ProtocolException::class.java) {
            WeshWire.read(DataInputStream(ByteArrayInputStream(raw.toByteArray())))
        }
        // Duplicate fingerprints in a query are refused.
        val dup = ByteArrayOutputStream().also { out ->
            val body = byteArrayOf(1, 13, 2) + ByteArray(32) + ByteArray(32)
            DataOutputStream(out).apply { writeInt(body.size); write(body) }
        }
        assertThrows(ProtocolException::class.java) {
            WeshWire.read(DataInputStream(ByteArrayInputStream(dup.toByteArray())))
        }
    }

    @Test fun mediaFramesRoundTrip() {
        val id = java.util.UUID.randomUUID().toString()
        val chunk = ByteArray(com.wesh.app.nexus.MediaLimits.CHUNK) { it.toByte() }
        listOf(
            WeshPacket.MediaOffer(id, "image/jpeg", "Foto de mamá.jpg", 123_456, ByteArray(32) { 7 }),
            WeshPacket.MediaRequest(id, listOf(0, 5, 2133)),
            WeshPacket.MediaChunk(id, 4, chunk),
            WeshPacket.MediaRefused(id)
        ).forEach { packet ->
            val decoded = roundTrip(packet)
            when (packet) {
                is WeshPacket.MediaOffer -> (decoded as WeshPacket.MediaOffer).let {
                    assertEquals(packet.name, it.name); assertEquals(packet.size, it.size)
                    assertArrayEquals(packet.sha256, it.sha256)
                }
                is WeshPacket.MediaChunk -> (decoded as WeshPacket.MediaChunk).let {
                    assertEquals(4, it.index); assertArrayEquals(chunk, it.data)
                }
                else -> assertEquals(packet, decoded)
            }
        }
    }

    @Test fun mediaFramesRejectOutOfBounds() {
        val id = java.util.UUID.randomUUID().toString()
        listOf(
            WeshPacket.MediaOffer(id, "IMAGE/JPEG", "a.jpg", 10, ByteArray(32)),
            WeshPacket.MediaOffer(id, "image/jpeg", "a.jpg", com.wesh.app.nexus.MediaLimits.MAX_SIZE + 1, ByteArray(32)),
            WeshPacket.MediaRequest(id, emptyList()),
            WeshPacket.MediaRequest(id, (0..8).toList()),
            WeshPacket.MediaRequest(id, listOf(1, 1)),
            WeshPacket.MediaChunk(id, 0, ByteArray(com.wesh.app.nexus.MediaLimits.CHUNK + 1))
        ).forEach { packet ->
            assertTrue(runCatching { encode(packet) }.isFailure)
        }
    }

    @Test fun groupFramesRoundTrip() {
        val group = java.util.UUID.randomUUID().toString()
        val id = java.util.UUID.randomUUID().toString()
        val members = listOf("a".repeat(64), "b".repeat(64), "c".repeat(64))
        val update = WeshPacket.GroupUpdate(group, 3, "Familia", members[0], members)
        assertEquals(update, roundTrip(update))
        val channel = update.copy(members = members.take(2), channel = true)
        assertEquals(channel, roundTrip(channel))
        assertEquals(WeshPacket.GroupMessage(group, id, "hola"), roundTrip(WeshPacket.GroupMessage(group, id, "hola")))
        assertEquals(WeshPacket.GroupAck(group, id), roundTrip(WeshPacket.GroupAck(group, id)))
        assertEquals(WeshPacket.GroupUpdateAck(group, 3), roundTrip(WeshPacket.GroupUpdateAck(group, 3)))
    }

    @Test fun groupFramesRejectOutOfBounds() {
        val group = java.util.UUID.randomUUID().toString()
        val a = "a".repeat(64)
        listOf(
            WeshPacket.GroupUpdate(group, 0, "x", a, listOf(a, "b".repeat(64))),
            WeshPacket.GroupUpdate(group, 1, " ", a, listOf(a, "b".repeat(64))),
            WeshPacket.GroupUpdate(group, 1, "x", a, listOf(a)),
            WeshPacket.GroupUpdate(group, 1, "x", a, List(33) { "%064x".format(it) }),
            WeshPacket.GroupUpdate(group, 1, "x", "A".repeat(64), listOf(a, "b".repeat(64))),
            WeshPacket.GroupUpdateAck(group, 0)
        ).forEach { packet ->
            assertTrue(runCatching { encode(packet) }.isFailure)
        }
    }

    @Test fun contentFramesRoundTrip() {
        val id = java.util.UUID.randomUUID().toString()
        val target = java.util.UUID.randomUUID().toString()
        listOf(
            WeshPacket.ContentAction(id, 1, 1, target, "👍"),
            WeshPacket.ContentAction(id, 1, 1, target, ""),
            WeshPacket.ContentAction(id, 1, 2, target, "texto corregido"),
            WeshPacket.ContentAction(id, 7, 42, target, "de una versión futura"),
            WeshPacket.ContentAck(id, true),
            WeshPacket.ContentAck(id, false),
            WeshPacket.Reply(id, target, "sí, a las 5")
        ).forEach { assertEquals(it, roundTrip(it)) }
    }

    @Test fun contentFramesRejectOutOfBounds() {
        val id = java.util.UUID.randomUUID().toString()
        listOf(
            WeshPacket.ContentAction(id, 0, 1, id, "x"),
            WeshPacket.ContentAction(id, 256, 1, id, "x"),
            WeshPacket.ContentAction(id, 1, 1, "no-uuid", "x"),
            WeshPacket.ContentAction(id, 1, 2, id, "x".repeat(4097)),
            WeshPacket.Reply(id, id, "")
        ).forEach { packet -> assertTrue(runCatching { encode(packet) }.isFailure) }
    }

    @Test fun typingIsOneByteAndRejectsOtherValues() {
        assertEquals(WeshPacket.Typing(true), roundTrip(WeshPacket.Typing(true)))
        assertEquals(WeshPacket.Typing(false), roundTrip(WeshPacket.Typing(false)))
        assertTrue(runCatching { WeshWire.read(input(lengthPrefixed(byteArrayOf(1, 27, 2)))) }.isFailure)
        assertTrue(runCatching { WeshWire.read(input(lengthPrefixed(byteArrayOf(1, 27, 1, 0)))) }.isFailure)
    }

    @Test fun callFramesRoundTripAndRejectOddAudio() {
        val id = java.util.UUID.randomUUID().toString()
        val audio = WeshPacket.CallAudio(id, 65535, ByteArray(com.wesh.app.nexus.CallRules.FRAME_BYTES) { it.toByte() })
        assertEquals(audio, roundTrip(audio))
        assertEquals(WeshPacket.CallSignal(id, 1), roundTrip(WeshPacket.CallSignal(id, 1)))
        listOf(
            WeshPacket.CallSignal(id, 0),
            WeshPacket.CallAudio(id, 1, ByteArray(3)),
            WeshPacket.CallAudio(id, 1, ByteArray(0)),
            WeshPacket.CallAudio(id, 70000, ByteArray(2)),
            WeshPacket.CallAudio(id, 1, ByteArray(com.wesh.app.nexus.CallRules.MAX_AUDIO + 2))
        ).forEach { packet -> assertTrue(runCatching { encode(packet) }.isFailure) }
    }

    @Test fun videoFramesRoundTripFitOneFrameAndRejectBadTurns() {
        val id = java.util.UUID.randomUUID().toString()
        val largest = WeshPacket.CallVideo(id, 65535, 3, ByteArray(com.wesh.app.nexus.CallRules.MAX_VIDEO) { (it * 31).toByte() })
        assertEquals(largest, roundTrip(largest))
        assertEquals(WeshPacket.CallSignal(id, 6), roundTrip(WeshPacket.CallSignal(id, 6)))
        listOf(
            WeshPacket.CallVideo(id, 1, 4, ByteArray(500)),
            WeshPacket.CallVideo(id, 1, 0, ByteArray(com.wesh.app.nexus.CallRules.MIN_VIDEO - 1)),
            WeshPacket.CallVideo(id, 1, 0, ByteArray(com.wesh.app.nexus.CallRules.MAX_VIDEO + 1)),
            WeshPacket.CallVideo(id, 70000, 0, ByteArray(500))
        ).forEach { packet -> assertTrue(runCatching { encode(packet) }.isFailure) }
    }

    @Test fun opusFramesRoundTripAndRejectEmptyOrTooMany() {
        val id = java.util.UUID.randomUUID().toString()
        val frames = listOf(ByteArray(60) { 1 }, ByteArray(com.wesh.app.nexus.CallRules.MAX_OPUS_FRAME) { 2 })
        val packet = WeshPacket.CallOpus(id, 7, frames)
        assertEquals(packet, roundTrip(packet))
        assertEquals(WeshPacket.CallSignal(id, 8), roundTrip(WeshPacket.CallSignal(id, 8)))
        listOf(
            WeshPacket.CallOpus(id, 1, emptyList()),
            WeshPacket.CallOpus(id, 1, List(com.wesh.app.nexus.CallRules.MAX_OPUS_FRAMES + 1) { ByteArray(10) }),
            WeshPacket.CallOpus(id, 1, listOf(ByteArray(0))),
            WeshPacket.CallOpus(id, 1, listOf(ByteArray(com.wesh.app.nexus.CallRules.MAX_OPUS_FRAME + 1)))
        ).forEach { bad -> assertTrue(runCatching { encode(bad) }.isFailure) }
    }

    @Test fun swarmFramesRoundTripAndFitTheLargestChunk() {
        val root = ByteArray(32) { (it * 7).toByte() }
        val group = java.util.UUID.randomUUID().toString()
        val id = java.util.UUID.randomUUID().toString()
        val file = WeshPacket.GroupFile(group, id, root, 12_345, "application/pdf", "plan.pdf")
        assertEquals(file, roundTrip(file))
        assertEquals(WeshPacket.SwarmHave(root, ByteArray(0)), roundTrip(WeshPacket.SwarmHave(root, ByteArray(0))))
        val have = WeshPacket.SwarmHave(root, ByteArray(com.wesh.app.nexus.SwarmLimits.MAX_BITMAP) { -1 })
        assertEquals(have, roundTrip(have))
        assertEquals(WeshPacket.SwarmRequest(root, listOf(0, 2133)), roundTrip(WeshPacket.SwarmRequest(root, listOf(0, 2133))))
        val chunk = WeshPacket.SwarmChunk(root, 2133, ByteArray(com.wesh.app.nexus.SwarmLimits.CHUNK) { it.toByte() },
            List(com.wesh.app.nexus.SwarmLimits.MAX_PROOF) { ByteArray(32) { k -> (k + it).toByte() } })
        assertEquals(chunk, roundTrip(chunk))
        assertEquals(WeshPacket.SwarmRefused(root), roundTrip(WeshPacket.SwarmRefused(root)))
        listOf(
            WeshPacket.GroupFile(group, id, ByteArray(31), 1, "image/png", "a.png"),
            WeshPacket.GroupFile(group, id, root, com.wesh.app.nexus.SwarmLimits.MAX_SIZE + 1, "image/png", "a.png"),
            WeshPacket.SwarmHave(root, ByteArray(com.wesh.app.nexus.SwarmLimits.MAX_BITMAP + 1)),
            WeshPacket.SwarmRequest(root, listOf(1, 1)),
            WeshPacket.SwarmRequest(root, List(9) { it }),
            WeshPacket.SwarmRequest(root, listOf(com.wesh.app.nexus.SwarmLimits.MAX_CHUNKS)),
            WeshPacket.SwarmChunk(root, 0, ByteArray(com.wesh.app.nexus.SwarmLimits.CHUNK + 1), emptyList()),
            WeshPacket.SwarmChunk(root, 0, ByteArray(1), List(13) { ByteArray(32) })
        ).forEach { packet -> assertTrue(runCatching { encode(packet) }.isFailure) }
    }

    @Test fun zoneFramesRoundTripAndAZoneMayStartWithOnlyItsCreator() {
        val zone = java.util.UUID.randomUUID().toString()
        val a = "a".repeat(64)
        val solo = WeshPacket.GroupUpdate(zone, 2, "Barrio", a, listOf(a), zone = true)
        assertEquals(solo, roundTrip(solo))
        val pair = WeshPacket.GroupUpdate(zone, 3, "Barrio", a, listOf(a, "b".repeat(64)), zone = true)
        assertEquals(pair, roundTrip(pair))
        assertTrue(runCatching { encode(WeshPacket.GroupUpdate(zone, 2, "Grupo", a, listOf(a))) }.isFailure)
        assertTrue(runCatching { encode(WeshPacket.GroupUpdate(zone, 2, "x", a, listOf(a, "b".repeat(64)), channel = true, zone = true)) }.isFailure)
        val have = WeshPacket.ZoneHave(zone, (0 until com.wesh.app.nexus.ZoneLimits.MAX_AUTHORS).associate { "%064x".format(it + 1) to it + 1L })
        assertEquals(have, roundTrip(have))
        assertEquals(WeshPacket.ZoneHave(zone, emptyMap()), roundTrip(WeshPacket.ZoneHave(zone, emptyMap())))
        val ops = WeshPacket.ZoneOps(zone, List(2) { ByteArray(7_000) { k -> (k + it).toByte() } })
        assertEquals(ops, roundTrip(ops))
        assertEquals(WeshPacket.ZoneJoin(zone), roundTrip(WeshPacket.ZoneJoin(zone)))
        listOf(
            WeshPacket.ZoneHave(zone, mapOf(a to 0L)),
            WeshPacket.ZoneHave(zone, (0..com.wesh.app.nexus.ZoneLimits.MAX_AUTHORS).associate { "%064x".format(it + 1) to 1L }),
            WeshPacket.ZoneOps(zone, emptyList()),
            WeshPacket.ZoneOps(zone, listOf(ByteArray(7_001))),
            WeshPacket.ZoneOps(zone, List(3) { ByteArray(7_000) })
        ).forEach { packet -> assertTrue(runCatching { encode(packet) }.isFailure) }
    }

    @Test fun timerActionRoundTrips() {
        val id = java.util.UUID.randomUUID().toString()
        val action = WeshPacket.ContentAction(id, 1, 4, java.util.UUID.randomUUID().toString(), "604800")
        assertEquals(action, roundTrip(action))
    }

    private fun encode(packet: WeshPacket): ByteArray =
        ByteArrayOutputStream().also { WeshWire.write(DataOutputStream(it), packet) }.toByteArray()

    private fun roundTrip(packet: WeshPacket): WeshPacket =
        WeshWire.read(DataInputStream(ByteArrayInputStream(encode(packet))))
}
