package com.wesh.app.nexus

import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * WR1 framing for narrow radios such as LoRa (WESH NEXT Block B, Long Range).
 *
 * Splits an already sealed WESH envelope into packets of at most 163 bytes and reassembles them.
 * Byte for byte the same format as `native/lora/wesh_radio.py`: "WR1", the first 16 bytes of the
 * envelope's SHA-256, index and count, then up to 140 bytes of payload. The radio never sees plaintext;
 * a radio acknowledgement is not a WESH delivery receipt.
 */
object RadioFrames {
    val MAGIC = byteArrayOf('W'.code.toByte(), 'R'.code.toByte(), '1'.code.toByte())
    const val HEADER = 23
    const val CHUNK = 140
    const val MAX_PACKET = HEADER + CHUNK
    const val MAX_BYTES = 16385
    const val MAX_CHUNKS = (MAX_BYTES + CHUNK - 1) / CHUNK

    fun valid(envelope: ByteArray) = envelope.size in 2..MAX_BYTES && (envelope[0].toInt() and 255) <= 7

    fun split(envelope: ByteArray): List<ByteArray> {
        require(valid(envelope)) { "Invalid envelope" }
        val digest = digest(envelope)
        val count = (envelope.size + CHUNK - 1) / CHUNK
        return (0 until count).map { index ->
            val end = minOf(envelope.size, (index + 1) * CHUNK)
            ByteBuffer.allocate(HEADER + end - index * CHUNK).put(MAGIC).put(digest)
                .putShort(index.toShort()).putShort(count.toShort())
                .put(envelope, index * CHUNK, end - index * CHUNK).array()
        }
    }

    internal fun digest(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data).copyOf(16)
}

/** Bounded reassembly: 16 envelopes in flight, each forgotten after an hour. */
class RadioReassembler(
    private val clock: () -> Long,
    private val maxPending: Int = 16,
    private val expiryMs: Long = 3_600_000
) {
    private class Pending(val started: Long, val count: Int, val parts: MutableMap<Int, ByteArray>)
    private val pending = LinkedHashMap<String, Pending>()

    val inFlight get() = pending.size

    /** Returns the whole envelope once its last packet arrives, or null. Invalid packets are ignored. */
    fun receive(packet: ByteArray): ByteArray? {
        val now = clock()
        pending.entries.removeAll { now - it.value.started >= expiryMs }
        if (packet.size <= RadioFrames.HEADER || packet.size > RadioFrames.MAX_PACKET) return null
        if (!packet.copyOfRange(0, 3).contentEquals(RadioFrames.MAGIC)) return null
        val buffer = ByteBuffer.wrap(packet, 19, 4)
        val index = buffer.short.toInt() and 0xFFFF
        val count = buffer.short.toInt() and 0xFFFF
        if (index >= count || count > RadioFrames.MAX_CHUNKS) return null
        val part = packet.copyOfRange(RadioFrames.HEADER, packet.size)
        if (index < count - 1 && part.size != RadioFrames.CHUNK) return null
        val digest = packet.copyOfRange(3, 19)
        val key = digest.joinToString("") { "%02x".format(it) }
        val entry = pending[key] ?: run {
            if (pending.size >= maxPending) return null
            Pending(now, count, HashMap()).also { pending[key] = it }
        }
        val known = entry.parts[index]
        if (entry.count != count || (known != null && !known.contentEquals(part))) return null
        entry.parts[index] = part
        if (entry.parts.size != count) return null
        pending.remove(key)
        val data = ByteArray(entry.parts.values.sumOf { it.size })
        var offset = 0
        for (i in 0 until count) entry.parts.getValue(i).let { it.copyInto(data, offset); offset += it.size }
        return data.takeIf { RadioFrames.valid(it) && RadioFrames.digest(it).contentEquals(digest) }
    }
}
