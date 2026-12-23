package com.wesh.app.nexus

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.BitSet

class SwarmTest {
    private fun sha(vararg parts: ByteArray) = MessageDigest.getInstance("SHA-256").run { parts.forEach(::update); digest() }
    private fun leaves(n: Int) = List(n) { Merkle.leaf(byteArrayOf(it.toByte(), (it shr 8).toByte())) }

    @Test fun rootMatchesTheRfcDefinitionForSmallTrees() {
        val l = leaves(3)
        // RFC 9162: k = 2 for n = 3, so MTH = H(1 || H(1 || l0 || l1) || l2).
        val expected = sha(byteArrayOf(1), sha(byteArrayOf(1), l[0], l[1]), l[2])
        assertArrayEquals(expected, Merkle.root(l))
        assertArrayEquals(l[0], Merkle.root(leaves(1)))
        assertArrayEquals(sha(byteArrayOf(0), byteArrayOf(7)), Merkle.leaf(byteArrayOf(7)))
    }

    @Test fun everyProofVerifiesAndAnyChangeFails() {
        for (n in 1..70) {
            val l = leaves(n)
            val root = Merkle.root(l)
            for (i in 0 until n) {
                val proof = Merkle.proof(l, i)
                assertTrue("n=$n i=$i", Merkle.verify(root, i, n, l[i], proof))
                if (n > 1) {
                    assertFalse(Merkle.verify(root, (i + 1) % n, n, l[i], proof))
                    val bent = proof.mapIndexed { k, p -> if (k == 0) p.copyOf().also { it[0] = (it[0] + 1).toByte() } else p }
                    assertFalse(Merkle.verify(root, i, n, l[i], bent))
                    assertFalse(Merkle.verify(root, i, n, l[i], proof.dropLast(1)))
                }
            }
        }
        assertTrue(Merkle.proof(leaves(SwarmLimits.MAX_CHUNKS), SwarmLimits.MAX_CHUNKS - 1).size <= SwarmLimits.MAX_PROOF)
    }

    @Test fun aChunkFromAnyDeviceIsCheckedAgainstTheRoot() {
        val size = SwarmLimits.CHUNK * 2L + 5
        val chunks = List(3) { i -> ByteArray(if (i < 2) SwarmLimits.CHUNK else 5) { (it * 31 + i).toByte() } }
        val hashes = chunks.map(Merkle::leaf)
        val manifest = SwarmManifest(Merkle.root(hashes), size, "image/png", "foto.png")
        assertEquals(3, manifest.chunks)
        assertTrue(manifest.check(2, chunks[2], Merkle.proof(hashes, 2)))
        val forged = chunks[2].copyOf().also { it[0] = (it[0] + 1).toByte() }
        assertFalse(manifest.check(2, forged, Merkle.proof(hashes, 2)))
        assertFalse(manifest.check(1, chunks[2], Merkle.proof(hashes, 2)))
        assertFalse(manifest.check(3, chunks[2], Merkle.proof(hashes, 2)))
    }

    @Test fun rarestChunksAreAskedFirstAndEachDeviceGetsItsOwnShare() {
        val planner = SwarmPlanner(20)
        planner.announce("ana", BitSet().apply { set(0, 20) })
        planner.announce("beto", BitSet().apply { set(0, 10) })
        // Chunks 10..19 only exist on ana, so she is asked for them first.
        assertEquals((10..17).toList(), planner.next("ana"))
        assertEquals((0..7).toList(), planner.next("beto"))
        assertEquals(emptyList<Int>(), planner.next("ana"))
        assertEquals(2, planner.useful)
        (10..17).forEach { assertEquals(SwarmPlanner.Outcome.STORED, planner.received("ana", it, true)) }
        assertEquals(listOf(18, 19, 8, 9), planner.next("ana"))
        assertEquals(SwarmPlanner.Outcome.UNEXPECTED, planner.received("beto", 18, true))
    }

    @Test fun aDeviceThatLeavesHandsItsChunksBackAndBadChunksStrikeIt() {
        val planner = SwarmPlanner(4)
        planner.announce("ana", BitSet().apply { set(0, 4) })
        planner.announce("beto", BitSet().apply { set(0, 4) })
        assertEquals(listOf(0, 1, 2, 3), planner.next("ana"))
        assertEquals(emptyList<Int>(), planner.next("beto"))
        planner.forget("ana")
        assertEquals(listOf(0, 1, 2, 3), planner.next("beto"))
        assertEquals(SwarmPlanner.Outcome.REJECTED, planner.received("beto", 0, false))
        assertFalse(planner.banned("beto"))
        assertEquals(SwarmPlanner.Outcome.REJECTED, planner.received("beto", 1, false))
        assertTrue(planner.banned("beto"))
        assertEquals(emptyList<Int>(), planner.next("beto"))
        planner.announce("carla", BitSet().apply { set(0, 2) })
        assertEquals(listOf(0, 1), planner.next("carla"))
        planner.received("carla", 0, true)
        assertEquals(SwarmPlanner.Outcome.DUPLICATE, planner.received("carla", 0, true))
        assertEquals(1, planner.received)
        assertFalse(planner.complete)
    }

    @Test fun aChunkTheDeviceNoLongerOffersIsAskedElsewhere() {
        val planner = SwarmPlanner(3)
        planner.announce("ana", BitSet().apply { set(0, 3) })
        assertEquals(listOf(0, 1, 2), planner.next("ana"))
        planner.announce("ana", BitSet().apply { set(0) })
        planner.announce("beto", BitSet().apply { set(0, 3) })
        assertEquals(listOf(1, 2), planner.next("beto"))
        assertEquals(SwarmPlanner.Outcome.STORED, planner.received("ana", 0, true))
    }

    @Test fun aResumedDownloadOnlyAsksForWhatIsMissing() {
        val have = BitSet().apply { set(0, 6) }
        val planner = SwarmPlanner(8, have)
        planner.announce("ana", BitSet().apply { set(0, 8); set(40) })
        assertEquals(listOf(6, 7), planner.next("ana"))
        planner.received("ana", 6, true)
        planner.received("ana", 7, true)
        assertTrue(planner.complete)
        assertEquals(0, planner.useful)
        val missing = SwarmDelta.missing(BitSet().apply { set(1) }, BitSet().apply { set(0, 3) }, 3)
        assertEquals(BitSet().apply { set(0); set(2) }, missing)
        assertNull(SwarmDelta.announcement(byteArrayOf(3), byteArrayOf(3)))
        assertArrayEquals(byteArrayOf(7), SwarmDelta.announcement(byteArrayOf(7), byteArrayOf(3)))
    }
}
