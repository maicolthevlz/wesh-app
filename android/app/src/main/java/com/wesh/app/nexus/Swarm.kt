package com.wesh.app.nexus

import java.security.MessageDigest
import java.util.BitSet

/**
 * WESH Swarm 1 (WESH NEXT Block D): a file is named by the Merkle root of its chunks, so any
 * authorized device that holds some chunks can serve them and the receiver checks every chunk on
 * arrival, whoever sent it.
 *
 * The tree is the Merkle Tree Hash of RFC 9162 section 2.1 with SHA-256: a leaf is
 * SHA-256(0x00 || chunk) and an inner node is SHA-256(0x01 || left || right). Inclusion proofs and
 * their verification follow sections 2.1.3.1 and 2.1.3.2 of the same RFC. Nothing here is a new
 * construction.
 */
object SwarmLimits {
    const val CHUNK = MediaLimits.CHUNK
    const val MAX_SIZE = MediaLimits.MAX_SIZE
    const val MAX_CHUNKS = ((MAX_SIZE + CHUNK - 1) / CHUNK).toInt()
    /** Enough for 2^12 leaves, more than [MAX_CHUNKS]. */
    const val MAX_PROOF = 12
    /** Chunks asked for at once from one device. */
    const val WINDOW = 8
    /** Chunks that failed their proof before a device is no longer asked in this download. */
    const val STRIKES = 2
    const val MAX_BITMAP = (MAX_CHUNKS + 7) / 8

    fun chunks(size: Long): Int = ((size + CHUNK - 1) / CHUNK).toInt()
}

object Merkle {
    fun leaf(chunk: ByteArray): ByteArray = sha256(byteArrayOf(0), chunk)

    fun node(left: ByteArray, right: ByteArray): ByteArray = sha256(byteArrayOf(1), left, right)

    /** MTH over leaf hashes. */
    fun root(leaves: List<ByteArray>): ByteArray {
        require(leaves.isNotEmpty())
        return hash(leaves, 0, leaves.size)
    }

    /** PATH(m, D[n]): the sibling hashes from the leaf up to the root. */
    fun proof(leaves: List<ByteArray>, index: Int): List<ByteArray> {
        require(index in leaves.indices)
        val path = ArrayList<ByteArray>()
        fun walk(from: Int, until: Int, m: Int) {
            val n = until - from
            if (n == 1) return
            val k = split(n)
            if (m < k) {
                walk(from, from + k, m)
                path += hash(leaves, from + k, until)
            } else {
                walk(from + k, until, m - k)
                path += hash(leaves, from, from + k)
            }
        }
        walk(0, leaves.size, index)
        return path
    }

    /** RFC 9162 section 2.1.3.2. */
    fun verify(root: ByteArray, index: Int, size: Int, leaf: ByteArray, proof: List<ByteArray>): Boolean {
        if (index < 0 || index >= size || root.size != 32 || proof.any { it.size != 32 }) return false
        var fn = index.toLong()
        var sn = size.toLong() - 1
        var r = leaf
        for (p in proof) {
            if (sn == 0L) return false
            if (fn and 1L == 1L || fn == sn) {
                r = node(p, r)
                if (fn and 1L == 0L) {
                    while (fn and 1L == 0L && fn != 0L) { fn = fn shr 1; sn = sn shr 1 }
                }
            } else {
                r = node(r, p)
            }
            fn = fn shr 1
            sn = sn shr 1
        }
        return sn == 0L && MessageDigest.isEqual(r, root)
    }

    private fun hash(leaves: List<ByteArray>, from: Int, until: Int): ByteArray {
        val n = until - from
        if (n == 1) return leaves[from]
        val k = split(n)
        return node(hash(leaves, from, from + k), hash(leaves, from + k, until))
    }

    /** The largest power of two smaller than [n]. */
    private fun split(n: Int): Int = Integer.highestOneBit(n - 1)

    private fun sha256(vararg parts: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").run { parts.forEach(::update); digest() }
}

/** What a group file is: its root, size, type and name. The root is the file's identity. */
class SwarmManifest(val root: ByteArray, val size: Long, val mime: String, val name: String) {
    init {
        require(root.size == 32) { "root" }
        require(size in 1..SwarmLimits.MAX_SIZE) { "size" }
        require(MediaLimits.MIME.matches(mime)) { "mime" }
        require(name.length in 1..MediaLimits.MAX_NAME && name.none { it.isISOControl() || it == '/' || it == '\\' }) { "name" }
    }

    val chunks get() = SwarmLimits.chunks(size)

    fun length(index: Int): Int {
        require(index in 0 until chunks)
        return if (index < chunks - 1) SwarmLimits.CHUNK else (size - index.toLong() * SwarmLimits.CHUNK).toInt()
    }

    /** True when [data] is chunk [index] of this file, whoever sent it. */
    fun check(index: Int, data: ByteArray, proof: List<ByteArray>): Boolean =
        index in 0 until chunks && data.size == length(index) && proof.size <= SwarmLimits.MAX_PROOF &&
            Merkle.verify(root, index, chunks, Merkle.leaf(data), proof)

    fun hex(): String = root.joinToString("") { "%02x".format(it) }
}

/**
 * Which device to ask for which chunk. Rarest chunks first, so a file survives the departure of any
 * one device sooner; a device that sends chunks failing their proof is struck and, after
 * [SwarmLimits.STRIKES], no longer asked during this download. Chunks are counted as received only
 * after they passed the proof.
 */
class SwarmPlanner(val chunks: Int, have: BitSet = BitSet()) {
    enum class Outcome { STORED, DUPLICATE, REJECTED, UNEXPECTED }

    private val have = have.clone() as BitSet
    private val sources = LinkedHashMap<String, BitSet>()
    private val inFlight = HashMap<Int, String>()
    private val strikes = HashMap<String, Int>()

    init {
        require(chunks in 1..SwarmLimits.MAX_CHUNKS && this.have.length() <= chunks)
    }

    val received get() = have.cardinality()
    val complete get() = received == chunks
    /** Devices that offered at least one chunk this phone still lacks. */
    val useful get() = sources.count { (source, map) -> !banned(source) && !SwarmDelta.missing(have, map, chunks).isEmpty }

    fun bitmap(): ByteArray = have.toByteArray()

    fun has(index: Int) = have[index]

    fun banned(source: String) = (strikes[source] ?: 0) >= SwarmLimits.STRIKES

    /**
     * Records what [source] holds. Bits past the end of the file are ignored. Chunks it was asked
     * for but no longer offers go back to the pool.
     */
    fun announce(source: String, bitmap: BitSet) {
        val offered = bitmap.get(0, chunks)
        sources[source] = offered
        inFlight.entries.removeAll { (index, asked) -> asked == source && !offered[index] }
    }

    /** [source] left: whatever it was asked for goes back to the pool. */
    fun forget(source: String) {
        sources.remove(source)
        inFlight.values.removeAll { it == source }
    }

    /** Up to [SwarmLimits.WINDOW] chunks in flight for [source], rarest first. */
    fun next(source: String): List<Int> {
        val offered = sources[source] ?: return emptyList()
        if (banned(source)) return emptyList()
        val busy = inFlight.values.count { it == source }
        val room = SwarmLimits.WINDOW - busy
        if (room <= 0) return emptyList()
        val candidates = ArrayList<Int>()
        var index = offered.nextSetBit(0)
        while (index in 0 until chunks) {
            if (!have[index] && index !in inFlight) candidates += index
            index = offered.nextSetBit(index + 1)
        }
        val rarity = candidates.associateWith { i -> sources.count { (s, map) -> map[i] && !banned(s) } }
        val chosen = candidates.sortedWith(compareBy<Int>({ rarity.getValue(it) }, { it })).take(room)
        chosen.forEach { inFlight[it] = source }
        return chosen
    }

    /** Checks the outcome of one chunk from [source]. [valid] is the result of [SwarmManifest.check]. */
    fun received(source: String, index: Int, valid: Boolean): Outcome {
        if (index !in 0 until chunks) return Outcome.UNEXPECTED
        if (inFlight[index] != source) return if (have[index]) Outcome.DUPLICATE else Outcome.UNEXPECTED
        inFlight.remove(index)
        if (!valid) {
            strikes[source] = (strikes[source] ?: 0) + 1
            sources[source]?.clear(index)
            return Outcome.REJECTED
        }
        have.set(index)
        return Outcome.STORED
    }

    /** Starts over when stored chunks turned out unreadable. */
    fun discard() {
        have.clear()
        inFlight.clear()
    }
}

/**
 * Delta: a device only sends its availability when it changed since it last told that peer, and
 * only asks for chunks it does not already hold, whichever group the file was shared in.
 */
object SwarmDelta {
    /** The bitmap to send to a peer, or null when the peer already has this exact one. */
    fun announcement(current: ByteArray, lastSent: ByteArray?): ByteArray? =
        if (lastSent != null && lastSent.contentEquals(current)) null else current

    /** Chunks [remote] could send that this phone lacks. */
    fun missing(local: BitSet, remote: BitSet, chunks: Int): BitSet =
        (remote.get(0, chunks)).apply { andNot(local) }
}
