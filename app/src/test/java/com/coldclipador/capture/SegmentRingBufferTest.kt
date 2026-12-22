package com.coldclipador.capture

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SegmentRingBufferTest {
    @Test fun removesOldestCompletedSegmentWhenOverLimit() {
        val dir = Files.createTempDirectory("coldclip-ring").toFile()
        try {
            val ring = SegmentRingBuffer(dir, retentionSeconds = 300, maxSegments = 2)
            val base = 1_000_000L
            val files = (0..2).map { index ->
                FileForTest.create(dir, "segment$index.mp4")
            }
            files.forEachIndexed { index, file ->
                val start = base + index * 1_000L
                ring.addSegment(SegmentRingBuffer.Segment(file, start, start + 900L))
            }
            assertEquals(2, ring.count())
            assertFalse(files[0].exists())
            assertTrue(files[1].exists())
            assertTrue(files[2].exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun acquiredWindowProtectsSegmentsUntilReleased() {
        val dir = Files.createTempDirectory("coldclip-window").toFile()
        try {
            val ring = SegmentRingBuffer(dir, retentionSeconds = 30, maxSegments = 10)
            val now = System.currentTimeMillis()
            val file = FileForTest.create(dir, "protected.mp4")
            ring.addSegment(SegmentRingBuffer.Segment(file, now - 20_000L, now - 10_000L))
            val snapshot = ring.acquireWindow(now, 30)
            assertEquals(1, snapshot.size)
            ring.releaseWindow(snapshot)
            assertTrue(file.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    private object FileForTest {
        fun create(dir: java.io.File, name: String): java.io.File =
            java.io.File(dir, name).apply { writeBytes(byteArrayOf(1, 2, 3)) }
    }
}
