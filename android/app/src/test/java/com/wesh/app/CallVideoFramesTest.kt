package com.wesh.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer

class CallVideoFramesTest {
    @Test fun picksASmall43SizeAndFallsBackToTheSmallest() {
        val sizes = listOf(1920 to 1080, 1280 to 720, 640 to 480, 352 to 288, 320 to 240, 176 to 144)
        assertEquals(320 to 240, CallVideoFrames.pick(sizes))
        assertEquals(640 to 360, CallVideoFrames.pick(listOf(1920 to 1080, 640 to 360)))
        assertEquals(1280 to 720, CallVideoFrames.pick(listOf(1920 to 1080, 1280 to 720)))
        assertNull(CallVideoFrames.pick(emptyList()))
    }

    @Test fun turnsFollowTheSensorAndTheScreen() {
        // Usual phones held upright: front sensor at 270, back sensor at 90.
        assertEquals(3, CallVideoFrames.turns(270, 0, front = true))
        assertEquals(1, CallVideoFrames.turns(90, 0, front = false))
        assertEquals(0, CallVideoFrames.turns(270, 90, front = true))
        assertEquals(0, CallVideoFrames.turns(90, 90, front = false))
        assertEquals(2, CallVideoFrames.turns(90, 270, front = false))
    }

    @Test fun convertsPlanarAndInterleavedChromaToNv21() {
        val width = 4
        val height = 2
        val y = ByteBuffer.wrap(ByteArray(8) { it.toByte() })
        // Planar U and V with a padded row: one chroma row of two samples.
        val planar = listOf(CallVideoFrames.Plane(y, 4, 1),
            CallVideoFrames.Plane(ByteBuffer.wrap(byteArrayOf(10, 11, 0, 0)), 4, 1),
            CallVideoFrames.Plane(ByteBuffer.wrap(byteArrayOf(20, 21, 0, 0)), 4, 1))
        val expected = byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 20, 10, 21, 11)
        assertArrayEquals(expected, CallVideoFrames.nv21(width, height, planar))
        // Semi-planar chroma (pixel stride 2), as most cameras hand it out.
        val interleaved = listOf(CallVideoFrames.Plane(ByteBuffer.wrap(ByteArray(8) { it.toByte() }), 4, 1),
            CallVideoFrames.Plane(ByteBuffer.wrap(byteArrayOf(10, 20, 11, 21)), 4, 2),
            CallVideoFrames.Plane(ByteBuffer.wrap(byteArrayOf(20, 11, 21, 0)), 4, 2))
        assertArrayEquals(expected, CallVideoFrames.nv21(width, height, interleaved))
        assertNull(CallVideoFrames.nv21(width, height, planar.take(2)))
    }
}
