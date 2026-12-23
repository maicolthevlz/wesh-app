package com.wesh.app

import com.wesh.app.nexus.CallRules
import com.wesh.app.nexus.ContentRules
import com.wesh.app.nexus.GroupRules
import com.wesh.app.nexus.MediaLimits
import com.wesh.app.nexus.SwarmLimits
import com.wesh.app.nexus.ZoneLimits

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ProtocolException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.UUID

internal sealed interface WeshPacket {
    data class Hello(val alias: String) : WeshPacket
    data class Message(val id: String, val body: String) : WeshPacket
    data class Receipt(val id: String) : WeshPacket
    data class RelayCard(val encoded: ByteArray, val willing: Boolean) : WeshPacket
    data class Relay(val encoded: ByteArray, val remaining: Int) : WeshPacket
    data class RelayAck(val id: String) : WeshPacket
    data object Heartbeat : WeshPacket
    /** WESH Pairing 1 steps, only valid in an introduction session negotiated as wesh/2. */
    data class PairCommit(val commitment: ByteArray) : WeshPacket
    data class PairNonce(val nonce: ByteArray) : WeshPacket
    data class PairReveal(val nonce: ByteArray) : WeshPacket
    data class PairConfirm(val accepted: Boolean) : WeshPacket
    /** Presence secret for WESH Presence 1, only sent to a verified contact over wesh/2. */
    data class PresenceKey(val secret: ByteArray) : WeshPacket
    /** HyperMesh 2.0 (wesh/2 only): "how likely are you to meet these people?" Up to 32 fingerprints. */
    data class MeshQuery(val destinations: List<String>) : WeshPacket
    /** HyperMesh 2.0 answer: delivery predictability per asked fingerprint, quantised to 0..255. */
    data class MeshVector(val entries: Map<String, Int>) : WeshPacket
    /** HyperMesh 2.0 relay frame: like [Relay], plus the copy budget handed over. */
    data class MeshRelay(val encoded: ByteArray, val remaining: Int, val copies: Int) : WeshPacket
    /** WESH Media 1: announces a file attached to message [id]. */
    data class MediaOffer(val id: String, val mime: String, val name: String, val size: Long, val sha256: ByteArray) : WeshPacket
    /** Receiver pulls up to 8 chunks it still lacks. */
    data class MediaRequest(val id: String, val indexes: List<Int>) : WeshPacket
    data class MediaChunk(val id: String, val index: Int, val data: ByteArray) : WeshPacket
    /** The receiver will not take the file (quota, or the hash failed twice). */
    data class MediaRefused(val id: String) : WeshPacket
    /** WESH Groups 1 (wesh/2 only): membership from the group's admin. */
    data class GroupUpdate(val group: String, val version: Long, val name: String, val admin: String, val members: List<String>,
        val channel: Boolean = false, val zone: Boolean = false) : WeshPacket
    data class GroupMessage(val group: String, val id: String, val body: String) : WeshPacket
    data class GroupAck(val group: String, val id: String) : WeshPacket
    data class GroupUpdateAck(val group: String, val version: Long) : WeshPacket
    /**
     * WESH Content 1 (wesh/2 only): a reaction, edit or delete request about [target]. [version] is
     * the content protocol version; a phone that does not know it answers "not applied".
     */
    data class ContentAction(val id: String, val version: Int, val kind: Int, val target: String, val text: String) : WeshPacket
    data class ContentAck(val id: String, val applied: Boolean) : WeshPacket
    /** A message that answers [target]. Peers without wesh/2 get it as a plain [Message]. */
    data class Reply(val id: String, val target: String, val body: String) : WeshPacket
    /** Whether the person is typing in this chat now (wesh/2 only). Never stored, expires on its own. */
    data class Typing(val active: Boolean) : WeshPacket
    /** WESH Live 1 (wesh/2 only): call setup and teardown. [kind] is a [com.wesh.app.nexus.CallSignalKind] code. */
    data class CallSignal(val call: String, val kind: Int) : WeshPacket
    /** 16-bit mono PCM at 16 kHz for an accepted call. Never stored. */
    /**
     * WESH Live 2 (wesh/2 only): one JPEG frame of a video call. [turns] says how many quarter turns
     * clockwise show it upright. Only sent after the other phone signalled VIDEO_READY.
     */
    data class CallVideo(val call: String, val sequence: Int, val turns: Int, val jpeg: ByteArray) : WeshPacket {
        override fun equals(other: Any?) = other is CallVideo && other.call == call && other.sequence == sequence &&
            other.turns == turns && other.jpeg.contentEquals(jpeg)
        override fun hashCode() = 31 * (31 * call.hashCode() + sequence) + jpeg.contentHashCode()
    }
    /** WESH Live 3 (wesh/2 only): one to three Opus frames of 20 ms. Only sent after OPUS_READY. */
    data class CallOpus(val call: String, val sequence: Int, val frames: List<ByteArray>) : WeshPacket {
        override fun equals(other: Any?) = other is CallOpus && other.call == call && other.sequence == sequence &&
            other.frames.size == frames.size && other.frames.indices.all { other.frames[it].contentEquals(frames[it]) }
        override fun hashCode() = 31 * call.hashCode() + sequence
    }
    data class CallAudio(val call: String, val sequence: Int, val pcm: ByteArray) : WeshPacket {
        override fun equals(other: Any?) = other is CallAudio && other.call == call && other.sequence == sequence && other.pcm.contentEquals(pcm)
        override fun hashCode() = call.hashCode() * 31 + sequence
    }
    /** WESH Air 1 (wesh/2 only): a group message that carries a file named by its Merkle [root]. */
    data class GroupFile(val group: String, val id: String, val root: ByteArray, val size: Long, val mime: String, val name: String) : WeshPacket {
        override fun equals(other: Any?) = other is GroupFile && other.group == group && other.id == id &&
            other.root.contentEquals(root) && other.size == size && other.mime == mime && other.name == name
        override fun hashCode() = id.hashCode()
    }
    /** WESH Swarm 1: which chunks of [root] this phone holds. An empty bitmap asks the peer for its own. */
    data class SwarmHave(val root: ByteArray, val bitmap: ByteArray) : WeshPacket {
        override fun equals(other: Any?) = other is SwarmHave && other.root.contentEquals(root) && other.bitmap.contentEquals(bitmap)
        override fun hashCode() = root.contentHashCode()
    }
    data class SwarmRequest(val root: ByteArray, val indexes: List<Int>) : WeshPacket {
        override fun equals(other: Any?) = other is SwarmRequest && other.root.contentEquals(root) && other.indexes == indexes
        override fun hashCode() = root.contentHashCode()
    }
    /** One chunk with its RFC 9162 inclusion proof, so the receiver checks it whoever sent it. */
    data class SwarmChunk(val root: ByteArray, val index: Int, val data: ByteArray, val proof: List<ByteArray>) : WeshPacket {
        override fun equals(other: Any?) = other is SwarmChunk && other.root.contentEquals(root) && other.index == index &&
            other.data.contentEquals(data) && other.proof.size == proof.size && other.proof.indices.all { other.proof[it].contentEquals(proof[it]) }
        override fun hashCode() = root.contentHashCode() * 31 + index
    }
    /** This phone will not serve [root] to the peer (not shared with it, or no longer held). */
    data class SwarmRefused(val root: ByteArray) : WeshPacket {
        override fun equals(other: Any?) = other is SwarmRefused && other.root.contentEquals(root)
        override fun hashCode() = root.contentHashCode()
    }
    /** WESH Zones 2.0: how far this phone holds each author's signed log of [zone] (contiguous sequence). */
    data class ZoneHave(val zone: String, val vector: Map<String, Long>) : WeshPacket
    /** Signed zone operations, passed on exactly as their authors signed them. */
    data class ZoneOps(val zone: String, val ops: List<ByteArray>) : WeshPacket {
        override fun equals(other: Any?) = other is ZoneOps && other.zone == zone && other.ops.size == ops.size &&
            ops.indices.all { other.ops[it].contentEquals(ops[it]) }
        override fun hashCode() = zone.hashCode() * 31 + ops.size
    }
    /** Asks the zone's creator, over the creator's own verified session, to be let in. */
    data class ZoneJoin(val zone: String) : WeshPacket
}

internal object WeshWire {
    private const val VERSION = 1
    private const val MAX_FRAME = 16400

    fun read(input: DataInputStream): WeshPacket {
        val size = input.readInt()
        if (size !in 2..MAX_FRAME) invalid()
        val bytes = ByteArray(size)
        input.readFully(bytes)
        val frame = DataInputStream(ByteArrayInputStream(bytes))
        if (frame.readUnsignedByte() != VERSION) invalid()
        val packet = when (frame.readUnsignedByte()) {
            1 -> WeshPacket.Hello(readText(frame, 72).also {
                if (it.length !in 1..18 || it.any(Char::isISOControl)) invalid()
            })
            2 -> WeshPacket.Message(readId(frame), readText(frame, 4096))
            3 -> WeshPacket.Receipt(readId(frame))
            4 -> WeshPacket.Heartbeat
            5 -> WeshPacket.RelayCard(readBytes(frame, 512), frame.readUnsignedByte().let { if (it !in 0..1) invalid(); it == 1 })
            6 -> WeshPacket.Relay(readBytes(frame, 16384), frame.readUnsignedByte().also { if (it !in 0..7) invalid() })
            7 -> WeshPacket.RelayAck(readId(frame))
            8 -> WeshPacket.PairCommit(readFixed(frame))
            9 -> WeshPacket.PairNonce(readFixed(frame))
            10 -> WeshPacket.PairReveal(readFixed(frame))
            11 -> WeshPacket.PairConfirm(frame.readUnsignedByte().let { if (it !in 0..1) invalid(); it == 1 })
            12 -> WeshPacket.PresenceKey(readFixed(frame))
            13 -> WeshPacket.MeshQuery(List(readCount(frame)) { readFingerprint(frame) }.also {
                if (it.toSet().size != it.size) invalid()
            })
            14 -> WeshPacket.MeshVector(List(readCount(frame)) { readFingerprint(frame) to frame.readUnsignedByte() }
                .let { pairs -> pairs.toMap().also { if (it.size != pairs.size) invalid() } })
            15 -> WeshPacket.MeshRelay(readBytes(frame, 16384),
                frame.readUnsignedByte().also { if (it !in 0..7) invalid() },
                frame.readUnsignedByte().also { if (it !in 1..MESH_MAX_COPIES) invalid() })
            16 -> WeshPacket.MediaOffer(readId(frame), readText(frame, 102).also { if (!MediaLimits.MIME.matches(it)) invalid() },
                readText(frame, 480).also { if (it.length !in 1..MediaLimits.MAX_NAME) invalid() },
                frame.readLong().also { if (it !in 1..MediaLimits.MAX_SIZE) invalid() }, readFixed(frame))
            17 -> WeshPacket.MediaRequest(readId(frame), List(frame.readUnsignedByte().also {
                if (it !in 1..MediaLimits.WINDOW) invalid() }) { frame.readUnsignedShort() }.also {
                if (it.toSet().size != it.size) invalid() })
            18 -> WeshPacket.MediaChunk(readId(frame), frame.readUnsignedShort(), readBytes(frame, MediaLimits.CHUNK))
            19 -> WeshPacket.MediaRefused(readId(frame))
            20 -> WeshPacket.GroupUpdate(readId(frame), frame.readLong().also { if (it < 1) invalid() },
                readText(frame, 160).also { if (it.trim().length !in 1..GroupRules.MAX_NAME) invalid() },
                readFingerprint(frame), List(readCount(frame).also { if (it < 1) invalid() }) { readFingerprint(frame) },
                false).let { update ->
                when (frame.readUnsignedByte()) {
                    0 -> update
                    1 -> update.copy(channel = true)
                    2 -> update.copy(zone = true)
                    else -> invalid()
                }.also { if (!it.zone && it.members.size < 2) invalid() }
            }
            21 -> WeshPacket.GroupMessage(readId(frame), readId(frame), readText(frame, 4096))
            22 -> WeshPacket.GroupAck(readId(frame), readId(frame))
            23 -> WeshPacket.GroupUpdateAck(readId(frame), frame.readLong().also { if (it < 1) invalid() })
            24 -> WeshPacket.ContentAction(readId(frame), frame.readUnsignedByte().also { if (it < 1) invalid() },
                frame.readUnsignedByte(), readId(frame), readOptionalText(frame, ContentRules.MAX_TEXT_BYTES))
            25 -> WeshPacket.ContentAck(readId(frame), when (frame.readUnsignedByte()) { 0 -> false; 1 -> true; else -> invalid() })
            26 -> WeshPacket.Reply(readId(frame), readId(frame), readText(frame, 4096))
            27 -> WeshPacket.Typing(when (frame.readUnsignedByte()) { 0 -> false; 1 -> true; else -> invalid() })
            28 -> WeshPacket.CallSignal(readId(frame), frame.readUnsignedByte().also { if (it !in 1..255) invalid() })
            29 -> WeshPacket.CallAudio(readId(frame), frame.readUnsignedShort(),
                readBytes(frame, CallRules.MAX_AUDIO).also { if (it.size < 2 || it.size % 2 != 0) invalid() })
            30 -> WeshPacket.GroupFile(readId(frame), readId(frame), readFixed(frame),
                frame.readLong().also { if (it !in 1..SwarmLimits.MAX_SIZE) invalid() },
                readText(frame, 102).also { if (!MediaLimits.MIME.matches(it)) invalid() },
                readText(frame, 480).also { if (it.length !in 1..MediaLimits.MAX_NAME) invalid() })
            31 -> WeshPacket.SwarmHave(readFixed(frame), frame.readUnsignedShort().let { size ->
                if (size > SwarmLimits.MAX_BITMAP || size > frame.available()) invalid()
                ByteArray(size).also(frame::readFully)
            })
            32 -> WeshPacket.SwarmRequest(readFixed(frame), List(frame.readUnsignedByte().also {
                if (it !in 1..SwarmLimits.WINDOW) invalid() }) { frame.readUnsignedShort() }.also {
                if (it.toSet().size != it.size || it.any { i -> i >= SwarmLimits.MAX_CHUNKS }) invalid() })
            33 -> WeshPacket.SwarmChunk(readFixed(frame), frame.readUnsignedShort().also { if (it >= SwarmLimits.MAX_CHUNKS) invalid() },
                readBytes(frame, SwarmLimits.CHUNK), List(frame.readUnsignedByte().also { if (it > SwarmLimits.MAX_PROOF) invalid() }) { readFixed(frame) })
            34 -> WeshPacket.SwarmRefused(readFixed(frame))
            35 -> WeshPacket.ZoneHave(readId(frame), List(frame.readUnsignedByte().also { if (it > ZoneLimits.MAX_AUTHORS) invalid() }) {
                readFingerprint(frame) to frame.readLong().also { if (it < 1) invalid() }
            }.also { if (it.map { e -> e.first }.toSet().size != it.size) invalid() }.toMap())
            36 -> WeshPacket.ZoneOps(readId(frame), List(frame.readUnsignedByte().also { if (it < 1) invalid() }) {
                readBytes(frame, ZoneLimits.MAX_OP_BYTES) })
            37 -> WeshPacket.ZoneJoin(readId(frame))
            38 -> WeshPacket.CallVideo(readId(frame), frame.readUnsignedShort(),
                frame.readUnsignedByte().also { if (it !in 0..3) invalid() },
                readBytes(frame, CallRules.MAX_VIDEO).also { if (it.size < CallRules.MIN_VIDEO) invalid() })
            39 -> WeshPacket.CallOpus(readId(frame), frame.readUnsignedShort(),
                List(frame.readUnsignedByte().also { if (it !in 1..CallRules.MAX_OPUS_FRAMES) invalid() }) {
                    readBytes(frame, CallRules.MAX_OPUS_FRAME) })
            else -> invalid()
        }
        if (frame.available() != 0) invalid()
        return packet
    }

    fun write(output: DataOutputStream, packet: WeshPacket) {
        val bytes = ByteArrayOutputStream()
        val frame = DataOutputStream(bytes)
        frame.writeByte(VERSION)
        when (packet) {
            is WeshPacket.Hello -> {
                frame.writeByte(1)
                writeText(frame, packet.alias, 72)
            }
            is WeshPacket.Message -> {
                frame.writeByte(2)
                writeId(frame, packet.id)
                writeText(frame, packet.body, 4096)
            }
            is WeshPacket.Receipt -> {
                frame.writeByte(3)
                writeId(frame, packet.id)
            }
            WeshPacket.Heartbeat -> frame.writeByte(4)
            is WeshPacket.RelayCard -> { frame.writeByte(5); writeBytes(frame, packet.encoded, 512); frame.writeByte(if (packet.willing) 1 else 0) }
            is WeshPacket.Relay -> { frame.writeByte(6); writeBytes(frame, packet.encoded, 16384); if (packet.remaining !in 0..7) invalid(); frame.writeByte(packet.remaining) }
            is WeshPacket.RelayAck -> { frame.writeByte(7); writeId(frame, packet.id) }
            is WeshPacket.PairCommit -> { frame.writeByte(8); writeFixed(frame, packet.commitment) }
            is WeshPacket.PairNonce -> { frame.writeByte(9); writeFixed(frame, packet.nonce) }
            is WeshPacket.PairReveal -> { frame.writeByte(10); writeFixed(frame, packet.nonce) }
            is WeshPacket.PairConfirm -> { frame.writeByte(11); frame.writeByte(if (packet.accepted) 1 else 0) }
            is WeshPacket.PresenceKey -> { frame.writeByte(12); writeFixed(frame, packet.secret) }
            is WeshPacket.MeshQuery -> {
                frame.writeByte(13)
                if (packet.destinations.size > MESH_MAX_ENTRIES || packet.destinations.toSet().size != packet.destinations.size) invalid()
                frame.writeByte(packet.destinations.size)
                packet.destinations.forEach { writeFingerprint(frame, it) }
            }
            is WeshPacket.MeshVector -> {
                frame.writeByte(14)
                if (packet.entries.size > MESH_MAX_ENTRIES) invalid()
                frame.writeByte(packet.entries.size)
                packet.entries.forEach { (fingerprint, p) ->
                    if (p !in 0..255) invalid()
                    writeFingerprint(frame, fingerprint)
                    frame.writeByte(p)
                }
            }
            is WeshPacket.MeshRelay -> {
                frame.writeByte(15)
                writeBytes(frame, packet.encoded, 16384)
                if (packet.remaining !in 0..7 || packet.copies !in 1..MESH_MAX_COPIES) invalid()
                frame.writeByte(packet.remaining)
                frame.writeByte(packet.copies)
            }
            is WeshPacket.MediaOffer -> {
                frame.writeByte(16)
                writeId(frame, packet.id)
                if (!MediaLimits.MIME.matches(packet.mime) || packet.name.length !in 1..MediaLimits.MAX_NAME ||
                    packet.size !in 1..MediaLimits.MAX_SIZE) invalid()
                writeText(frame, packet.mime, 102)
                writeText(frame, packet.name, 480)
                frame.writeLong(packet.size)
                writeFixed(frame, packet.sha256)
            }
            is WeshPacket.MediaRequest -> {
                frame.writeByte(17)
                writeId(frame, packet.id)
                if (packet.indexes.size !in 1..MediaLimits.WINDOW || packet.indexes.toSet().size != packet.indexes.size ||
                    packet.indexes.any { it !in 0..65535 }) invalid()
                frame.writeByte(packet.indexes.size)
                packet.indexes.forEach(frame::writeShort)
            }
            is WeshPacket.MediaChunk -> {
                frame.writeByte(18)
                writeId(frame, packet.id)
                if (packet.index !in 0..65535) invalid()
                frame.writeShort(packet.index)
                writeBytes(frame, packet.data, MediaLimits.CHUNK)
            }
            is WeshPacket.MediaRefused -> { frame.writeByte(19); writeId(frame, packet.id) }
            is WeshPacket.GroupUpdate -> {
                frame.writeByte(20)
                writeId(frame, packet.group)
                if (packet.version < 1 || packet.name.trim().length !in 1..GroupRules.MAX_NAME ||
                    packet.members.size !in (if (packet.zone) 1 else 2)..GroupRules.MAX_MEMBERS || packet.channel && packet.zone) invalid()
                frame.writeLong(packet.version)
                writeText(frame, packet.name, 160)
                writeFingerprint(frame, packet.admin)
                frame.writeByte(packet.members.size)
                packet.members.forEach { writeFingerprint(frame, it) }
                frame.writeByte(if (packet.zone) 2 else if (packet.channel) 1 else 0)
            }
            is WeshPacket.GroupMessage -> {
                frame.writeByte(21)
                writeId(frame, packet.group)
                writeId(frame, packet.id)
                writeText(frame, packet.body, 4096)
            }
            is WeshPacket.GroupAck -> { frame.writeByte(22); writeId(frame, packet.group); writeId(frame, packet.id) }
            is WeshPacket.GroupUpdateAck -> {
                frame.writeByte(23)
                writeId(frame, packet.group)
                if (packet.version < 1) invalid()
                frame.writeLong(packet.version)
            }
            is WeshPacket.ContentAction -> {
                frame.writeByte(24)
                writeId(frame, packet.id)
                if (packet.version !in 1..255 || packet.kind !in 0..255) invalid()
                frame.writeByte(packet.version)
                frame.writeByte(packet.kind)
                writeId(frame, packet.target)
                writeOptionalText(frame, packet.text, ContentRules.MAX_TEXT_BYTES)
            }
            is WeshPacket.ContentAck -> { frame.writeByte(25); writeId(frame, packet.id); frame.writeByte(if (packet.applied) 1 else 0) }
            is WeshPacket.Reply -> {
                frame.writeByte(26)
                writeId(frame, packet.id)
                writeId(frame, packet.target)
                writeText(frame, packet.body, 4096)
            }
            is WeshPacket.Typing -> { frame.writeByte(27); frame.writeByte(if (packet.active) 1 else 0) }
            is WeshPacket.CallSignal -> {
                frame.writeByte(28)
                writeId(frame, packet.call)
                if (packet.kind !in 1..255) invalid()
                frame.writeByte(packet.kind)
            }
            is WeshPacket.CallAudio -> {
                frame.writeByte(29)
                writeId(frame, packet.call)
                if (packet.sequence !in 0..65535 || packet.pcm.size < 2 || packet.pcm.size % 2 != 0) invalid()
                frame.writeShort(packet.sequence)
                writeBytes(frame, packet.pcm, CallRules.MAX_AUDIO)
            }
            is WeshPacket.CallOpus -> {
                frame.writeByte(39)
                writeId(frame, packet.call)
                if (packet.sequence !in 0..65535 || packet.frames.size !in 1..CallRules.MAX_OPUS_FRAMES) invalid()
                frame.writeShort(packet.sequence)
                frame.writeByte(packet.frames.size)
                packet.frames.forEach { writeBytes(frame, it, CallRules.MAX_OPUS_FRAME) }
            }
            is WeshPacket.CallVideo -> {
                frame.writeByte(38)
                writeId(frame, packet.call)
                if (packet.sequence !in 0..65535 || packet.turns !in 0..3 || packet.jpeg.size !in CallRules.MIN_VIDEO..CallRules.MAX_VIDEO) invalid()
                frame.writeShort(packet.sequence)
                frame.writeByte(packet.turns)
                writeBytes(frame, packet.jpeg, CallRules.MAX_VIDEO)
            }
            is WeshPacket.GroupFile -> {
                frame.writeByte(30)
                writeId(frame, packet.group)
                writeId(frame, packet.id)
                writeFixed(frame, packet.root)
                if (packet.size !in 1..SwarmLimits.MAX_SIZE || !MediaLimits.MIME.matches(packet.mime) ||
                    packet.name.length !in 1..MediaLimits.MAX_NAME) invalid()
                frame.writeLong(packet.size)
                writeText(frame, packet.mime, 102)
                writeText(frame, packet.name, 480)
            }
            is WeshPacket.SwarmHave -> {
                frame.writeByte(31)
                writeFixed(frame, packet.root)
                if (packet.bitmap.size > SwarmLimits.MAX_BITMAP) invalid()
                frame.writeShort(packet.bitmap.size)
                frame.write(packet.bitmap)
            }
            is WeshPacket.SwarmRequest -> {
                frame.writeByte(32)
                writeFixed(frame, packet.root)
                if (packet.indexes.size !in 1..SwarmLimits.WINDOW || packet.indexes.toSet().size != packet.indexes.size ||
                    packet.indexes.any { it !in 0 until SwarmLimits.MAX_CHUNKS }) invalid()
                frame.writeByte(packet.indexes.size)
                packet.indexes.forEach(frame::writeShort)
            }
            is WeshPacket.SwarmChunk -> {
                frame.writeByte(33)
                writeFixed(frame, packet.root)
                if (packet.index !in 0 until SwarmLimits.MAX_CHUNKS || packet.proof.size > SwarmLimits.MAX_PROOF) invalid()
                frame.writeShort(packet.index)
                writeBytes(frame, packet.data, SwarmLimits.CHUNK)
                frame.writeByte(packet.proof.size)
                packet.proof.forEach { writeFixed(frame, it) }
            }
            is WeshPacket.SwarmRefused -> { frame.writeByte(34); writeFixed(frame, packet.root) }
            is WeshPacket.ZoneHave -> {
                frame.writeByte(35)
                writeId(frame, packet.zone)
                if (packet.vector.size > ZoneLimits.MAX_AUTHORS || packet.vector.values.any { it < 1 }) invalid()
                frame.writeByte(packet.vector.size)
                packet.vector.toSortedMap().forEach { (author, seq) -> writeFingerprint(frame, author); frame.writeLong(seq) }
            }
            is WeshPacket.ZoneOps -> {
                frame.writeByte(36)
                writeId(frame, packet.zone)
                if (packet.ops.size !in 1..255) invalid()
                frame.writeByte(packet.ops.size)
                packet.ops.forEach { writeBytes(frame, it, ZoneLimits.MAX_OP_BYTES) }
            }
            is WeshPacket.ZoneJoin -> { frame.writeByte(37); writeId(frame, packet.zone) }
        }
        if (bytes.size() > MAX_FRAME) invalid()
        output.writeInt(bytes.size())
        bytes.writeTo(output)
        output.flush()
    }

    const val MESH_MAX_ENTRIES = 32
    const val MESH_MAX_COPIES = 16

    private fun readCount(frame: DataInputStream): Int =
        frame.readUnsignedByte().also { if (it > MESH_MAX_ENTRIES) invalid() }

    private fun readFingerprint(frame: DataInputStream): String {
        if (frame.available() < 32) invalid()
        return ByteArray(32).also(frame::readFully).joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun writeFingerprint(frame: DataOutputStream, fingerprint: String) {
        if (!Regex("[0-9a-f]{64}").matches(fingerprint)) invalid()
        frame.write(ByteArray(32) { fingerprint.substring(it * 2, it * 2 + 2).toInt(16).toByte() })
    }

    private fun readBytes(frame: DataInputStream, max: Int): ByteArray {
        val size = frame.readUnsignedShort()
        if (size !in 1..max || size > frame.available()) invalid()
        return ByteArray(size).also(frame::readFully)
    }

    private fun writeBytes(frame: DataOutputStream, bytes: ByteArray, max: Int) {
        if (bytes.size !in 1..max) invalid()
        frame.writeShort(bytes.size)
        frame.write(bytes)
    }

    private fun readFixed(frame: DataInputStream): ByteArray {
        if (frame.available() < 32) invalid()
        return ByteArray(32).also(frame::readFully)
    }

    private fun writeFixed(frame: DataOutputStream, bytes: ByteArray) {
        if (bytes.size != 32) invalid()
        frame.write(bytes)
    }

    private fun readText(frame: DataInputStream, max: Int): String = decodeText(frame, frame.readUnsignedShort(), max)

    private fun decodeText(frame: DataInputStream, size: Int, max: Int): String {
        if (size !in 1..max || size > frame.available()) invalid()
        val bytes = ByteArray(size).also(frame::readFully)
        return Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    }

    private fun writeText(frame: DataOutputStream, text: String, max: Int) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size !in 1..max) invalid()
        frame.writeShort(bytes.size)
        frame.write(bytes)
    }

    private fun readOptionalText(frame: DataInputStream, max: Int): String {
        val size = frame.readUnsignedShort()
        return if (size == 0) "" else decodeText(frame, size, max)
    }

    private fun writeOptionalText(frame: DataOutputStream, text: String, max: Int) {
        if (text.isEmpty()) frame.writeShort(0) else writeText(frame, text, max)
    }

    private fun readId(frame: DataInputStream): String =
        UUID(frame.readLong(), frame.readLong()).toString()

    private fun writeId(frame: DataOutputStream, id: String) {
        val uuid = UUID.fromString(id)
        if (uuid.toString() != id) invalid()
        frame.writeLong(uuid.mostSignificantBits)
        frame.writeLong(uuid.leastSignificantBits)
    }

    private fun invalid(): Nothing = throw ProtocolException("Invalid WESH frame")
}
