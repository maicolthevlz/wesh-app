package com.wesh.app.nexus

import java.util.BitSet

/**
 * WESH Media 1 (WESH NEXT Block C): files travel inside an authenticated wesh/2 session as numbered
 * chunks that the receiver pulls. The receiver keeps a bitmap of what it already has, so a transfer
 * resumes after any interruption, and confirms the message only after the whole file matches the
 * SHA-256 announced by the sender.
 */
object MediaLimits {
    const val CHUNK = 12 * 1024
    const val MAX_SIZE = 25L * 1024 * 1024
    const val WINDOW = 8
    const val MAX_NAME = 120
    val MIME = Regex("^[a-z0-9][a-z0-9.+-]{0,40}/[a-z0-9][a-z0-9.+-]{0,60}$")
    /**
     * A voice note that the receiving WESH plays once and then deletes. The flag travels as the type,
     * so the wire format is unchanged; older versions see an ordinary audio file and keep it.
     */
    const val ONCE_MIME = "audio/vnd.wesh.once+mp4"
    /** A photo shown once, full screen, then deleted on the receiving phone. Always a re-encoded JPEG. */
    const val ONCE_IMAGE_MIME = "image/vnd.wesh.once+jpeg"

    fun once(mime: String) = mime == ONCE_MIME || mime == ONCE_IMAGE_MIME

    fun chunks(size: Long): Int = ((size + CHUNK - 1) / CHUNK).toInt()
}

/**
 * How far an outgoing file got, as the sender can tell from the chunks it was asked for. The receiver
 * asks for its lowest missing chunks first, so everything below the lowest index in a request is
 * already there. Kept in memory only: after a restart it starts again from the next request.
 */
class MediaSendProgress(private val now: () -> Long = System::currentTimeMillis) {
    private class Seen(val served: BitSet, var floor: Int, var shownAt: Long)
    private val files = HashMap<String, Seen>()

    /** Records a served request. Returns true when it is worth refreshing the screen (twice a second). */
    @Synchronized
    fun served(id: String, indexes: List<Int>): Boolean {
        if (indexes.isEmpty()) return false
        val seen = files.getOrPut(id) { Seen(BitSet(), 0, -1) }
        indexes.forEach(seen.served::set)
        seen.floor = maxOf(seen.floor, indexes.min())
        val time = now()
        if (seen.shownAt >= 0 && time - seen.shownAt < 500) return false
        seen.shownAt = time
        return true
    }

    @Synchronized
    fun bytes(id: String, size: Long): Long {
        val seen = files[id] ?: return 0
        val chunks = maxOf(seen.floor, seen.served.cardinality()).toLong()
        return minOf(size, chunks * MediaLimits.CHUNK)
    }

    @Synchronized
    fun forget(id: String) { files.remove(id) }

    companion object {
        val shared = MediaSendProgress()
    }
}

class MediaDescriptor(
    val id: String,
    val mime: String,
    val name: String,
    val size: Long,
    val sha256: ByteArray
) {
    init {
        require(size in 1..MediaLimits.MAX_SIZE) { "size" }
        require(MediaLimits.MIME.matches(mime)) { "mime" }
        require(name.length in 1..MediaLimits.MAX_NAME && name.none { it.isISOControl() || it == '/' || it == '\\' }) { "name" }
        require(sha256.size == 32) { "sha256" }
    }

    val chunks get() = MediaLimits.chunks(size)

    fun length(index: Int): Int {
        require(index in 0 until chunks)
        return if (index < chunks - 1) MediaLimits.CHUNK else (size - index.toLong() * MediaLimits.CHUNK).toInt()
    }
}

/** Receiver side: which chunks to ask for next and whether a chunk fits. */
class MediaInbox(val descriptor: MediaDescriptor, have: ByteArray? = null) {
    private val have: BitSet = have?.let { BitSet.valueOf(it) } ?: BitSet()
    private val asked = LinkedHashSet<Int>()

    init {
        require(this.have.length() <= descriptor.chunks) { "bitmap" }
    }

    val received get() = have.cardinality()
    val complete get() = received == descriptor.chunks
    val receivedBytes: Long get() = (0 until descriptor.chunks).filter(have::get).sumOf { descriptor.length(it).toLong() }

    /** Up to [MediaLimits.WINDOW] chunks in flight, lowest missing first. */
    fun next(): List<Int> {
        val wanted = ArrayList<Int>()
        var index = have.nextClearBit(0)
        while (asked.size + wanted.size < MediaLimits.WINDOW && index < descriptor.chunks) {
            if (index !in asked) wanted += index
            index = have.nextClearBit(index + 1)
        }
        asked += wanted
        return wanted
    }

    /** True when the chunk was asked for, is new and has the expected length. */
    fun accept(index: Int, length: Int): Boolean {
        if (index !in 0 until descriptor.chunks || have[index] || index !in asked) return false
        if (length != descriptor.length(index)) return false
        asked -= index
        have.set(index)
        return true
    }

    /** After a reconnection nothing is in flight any more. */
    fun reset() = asked.clear()

    /** Starts over when the assembled file did not match its hash. */
    fun discard() {
        have.clear()
        asked.clear()
    }

    fun bitmap(): ByteArray = have.toByteArray()
}

/** Sender side: a request is served only for known chunks and within the window. */
object MediaOutbox {
    fun valid(descriptor: MediaDescriptor, indexes: List<Int>): Boolean =
        indexes.size in 1..MediaLimits.WINDOW && indexes.toSet().size == indexes.size &&
            indexes.all { it in 0 until descriptor.chunks }
}
