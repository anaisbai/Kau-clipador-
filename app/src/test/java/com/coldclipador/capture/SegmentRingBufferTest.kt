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
            val base = System.currentTimeMillis()
            val files = (0..2).map { index ->
                createSegmentFile(dir, "segment$index.mp4")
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

    @Test fun acquiredWindowProtectsSegmentsDuringConcurrentPruning() {
        val dir = Files.createTempDirectory("coldclip-window").toFile()
        try {
            val ring = SegmentRingBuffer(dir, retentionSeconds = 300, maxSegments = 1)
            val now = System.currentTimeMillis()
            val protectedFile = createSegmentFile(dir, "protected.mp4")
            ring.addSegment(
                SegmentRingBuffer.Segment(protectedFile, now - 20_000L, now - 10_000L)
            )
            val snapshot = ring.acquireWindow(now, 30)

            val newerFile = createSegmentFile(dir, "newer.mp4")
            ring.addSegment(SegmentRingBuffer.Segment(newerFile, now, now + 1_000L))

            assertTrue(protectedFile.exists())
            assertTrue(newerFile.exists())
            assertEquals(2, ring.count())

            ring.releaseWindow(snapshot, System.currentTimeMillis())
            assertFalse(protectedFile.exists())
            assertTrue(newerFile.exists())
            assertEquals(1, ring.count())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun reportsGapsBetweenFinalizedSegments() {
        val dir = Files.createTempDirectory("coldclip-gaps").toFile()
        try {
            val ring = SegmentRingBuffer(dir, retentionSeconds = 300)
            val now = System.currentTimeMillis()
            val first = createSegmentFile(dir, "first.mp4")
            val second = createSegmentFile(dir, "second.mp4")
            ring.addSegment(SegmentRingBuffer.Segment(first, now, now + 1_000L))
            ring.addSegment(SegmentRingBuffer.Segment(second, now + 1_120L, now + 2_000L))

            val gaps = ring.findGaps(toleranceMs = 50L)
            assertEquals(1, gaps.size)
            assertEquals(120L, gaps.single().durationMs)
        } finally {
            dir.deleteRecursively()
        }
    }


    @Test fun prunesOldestUnprotectedSegmentEvenWhenOldestIsExported() {
        val dir = Files.createTempDirectory("coldclip-protected-prune").toFile()
        try {
            val ring = SegmentRingBuffer(dir, retentionSeconds = 300, maxSegments = 2)
            val now = System.currentTimeMillis()
            val protectedFile = createSegmentFile(dir, "protected-oldest.mp4")
            val middleFile = createSegmentFile(dir, "middle.mp4")
            val newestFile = createSegmentFile(dir, "newest.mp4")

            ring.addSegment(
                SegmentRingBuffer.Segment(protectedFile, now - 3_000L, now - 2_000L)
            )
            val snapshot = ring.acquireWindow(now, 10)
            ring.addSegment(
                SegmentRingBuffer.Segment(middleFile, now - 1_000L, now - 500L)
            )
            ring.addSegment(
                SegmentRingBuffer.Segment(newestFile, now, now + 500L)
            )

            assertTrue(protectedFile.exists())
            assertFalse(middleFile.exists())
            assertTrue(newestFile.exists())
            assertEquals(2, ring.count())

            ring.releaseWindow(snapshot, now + 500L)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun overlappingExportsKeepSharedSegmentsUntilBothFinish() {
        val dir = Files.createTempDirectory("coldclip-overlapping-exports").toFile()
        try {
            val ring = SegmentRingBuffer(dir, retentionSeconds = 300, maxSegments = 2)
            val now = System.currentTimeMillis()
            val first = createSegmentFile(dir, "shared-first.mp4")
            val second = createSegmentFile(dir, "shared-second.mp4")
            val newest = createSegmentFile(dir, "freshest.mp4")
            ring.addSegment(SegmentRingBuffer.Segment(first, now - 4_000L, now - 3_000L))
            ring.addSegment(SegmentRingBuffer.Segment(second, now - 2_000L, now - 1_000L))

            val exportA = ring.acquireWindow(now, 10)
            val exportB = ring.acquireWindow(now, 10)
            ring.addSegment(SegmentRingBuffer.Segment(newest, now, now + 500L))

            ring.releaseWindow(exportA, now + 500L)
            assertTrue(first.exists())
            assertTrue(second.exists())
            assertTrue(newest.exists())
            assertEquals(3, ring.count())

            ring.releaseWindow(exportB, now + 500L)
            assertFalse(first.exists())
            assertTrue(second.exists())
            assertTrue(newest.exists())
            assertEquals(2, ring.count())
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun createSegmentFile(dir: java.io.File, name: String): java.io.File =
        java.io.File(dir, name).apply { writeBytes(byteArrayOf(1, 2, 3)) }

    @Test fun completeWindowReturnsOnlyWhenRequestedDurationIsCovered() {
        val dir = Files.createTempDirectory("coldclip-complete-window").toFile()
        try {
            val ring = SegmentRingBuffer(dir, retentionSeconds = 300)
            val start = System.currentTimeMillis()
            val files = listOf("a.mp4", "b.mp4", "c.mp4").map { createSegmentFile(dir, it) }
            ring.addSegment(SegmentRingBuffer.Segment(files[0], start, start + 10_000L))
            ring.addSegment(SegmentRingBuffer.Segment(files[1], start + 10_000L, start + 20_000L))
            ring.addSegment(SegmentRingBuffer.Segment(files[2], start + 20_000L, start + 30_000L))

            val snapshot = ring.acquireCompleteWindow(start + 30_000L, 30)
            assertEquals(3, snapshot.size)
            snapshot.forEach { assertTrue(it.file.exists()) }
            ring.releaseWindow(snapshot, start + 30_000L)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun completeWindowRejectsTimelineGaps() {
        val dir = Files.createTempDirectory("coldclip-incomplete-window").toFile()
        try {
            val ring = SegmentRingBuffer(dir, retentionSeconds = 300)
            val start = System.currentTimeMillis()
            val first = createSegmentFile(dir, "first.mp4")
            val second = createSegmentFile(dir, "second.mp4")
            ring.addSegment(SegmentRingBuffer.Segment(first, start, start + 10_000L))
            ring.addSegment(SegmentRingBuffer.Segment(second, start + 10_500L, start + 30_000L))

            assertTrue(ring.acquireCompleteWindow(start + 30_000L, 30).isEmpty())
            assertTrue(ring.acquireCompleteWindow(start + 30_000L, 20).isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun completeWindowAllowsSmallBoundaryJitterWithinTolerance() {
        val dir = Files.createTempDirectory("coldclip-window-tolerance").toFile()
        try {
            val ring = SegmentRingBuffer(dir, retentionSeconds = 300)
            val start = System.currentTimeMillis()
            val first = createSegmentFile(dir, "first.mp4")
            val second = createSegmentFile(dir, "second.mp4")
            ring.addSegment(SegmentRingBuffer.Segment(first, start, start + 10_000L))
            ring.addSegment(SegmentRingBuffer.Segment(second, start + 10_050L, start + 20_000L))

            val snapshot = ring.acquireCompleteWindow(start + 20_000L, 20, toleranceMs = 100L)
            assertEquals(2, snapshot.size)
            ring.releaseWindow(snapshot, start + 20_000L)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun completeWindowRejectsBufferThatHasNotWarmedUp() {
        val dir = Files.createTempDirectory("coldclip-buffer-warmup").toFile()
        try {
            val ring = SegmentRingBuffer(dir, retentionSeconds = 300)
            val start = System.currentTimeMillis()
            val first = createSegmentFile(dir, "warmup.mp4")
            ring.addSegment(SegmentRingBuffer.Segment(first, start + 1_000L, start + 30_000L))
            assertTrue(ring.acquireCompleteWindow(start + 30_000L, 30).isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

}
