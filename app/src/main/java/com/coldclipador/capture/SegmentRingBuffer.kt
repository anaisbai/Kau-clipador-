package com.coldclipador.capture

import java.io.File

/**
 * Bounded index for already-finalized MP4 segments.
 *
 * A MediaCodec segment writer must call addSegment only after the MP4 muxer
 * has been stopped successfully. This class never deletes a segment while a
 * clip export is holding a snapshot of its files.
 */
class SegmentRingBuffer(
    private val directory: File,
    private val retentionSeconds: Int,
    private val maxSegments: Int = 100
) {
    data class Segment(
        val file: File,
        val startedAtMs: Long,
        val endedAtMs: Long
    ) {
        init {
            require(endedAtMs > startedAtMs)
        }
    }

    private val lock = Any()
    private val segments = mutableListOf<Segment>()
    private val protectedPaths = mutableSetOf<String>()

    init {
        require(retentionSeconds > 0)
        require(maxSegments in 1..100)
        if (!directory.exists()) directory.mkdirs()
    }

    /** Register a completed segment; incomplete files are ignored. */
    fun addSegment(segment: Segment) = synchronized(lock) {
        require(segment.file.isFile && segment.file.length() > 0L) {
            "O segmento precisa estar finalizado e não vazio"
        }
        segments.removeAll { it.file.canonicalPath == segment.file.canonicalPath }
        segments.add(segment)
        segments.sortBy { it.startedAtMs }
        pruneLocked(segment.endedAtMs)
    }

    /** Snapshot of segments intersecting the requested trailing time window. */
    fun acquireWindow(nowMs: Long, durationSeconds: Int): List<Segment> =
        synchronized(lock) {
            require(durationSeconds > 0)
            pruneLocked(nowMs)
            val fromMs = nowMs - durationSeconds * 1_000L
            val selected = segments.filter {
                it.endedAtMs > fromMs && it.startedAtMs < nowMs
            }
            selected.forEach { protectedPaths.add(it.file.canonicalPath) }
            selected
        }

    /** Release a previously acquired snapshot after export/muxing finishes. */
    fun releaseWindow(snapshot: List<Segment>) = synchronized(lock) {
        snapshot.forEach { protectedPaths.remove(it.file.canonicalPath) }
        pruneLocked(System.currentTimeMillis())
    }

    fun count(): Int = synchronized(lock) { segments.size }

    private fun pruneLocked(nowMs: Long) {
        val cutoff = nowMs - retentionSeconds * 1_000L
        val iterator = segments.iterator()
        while (iterator.hasNext()) {
            val segment = iterator.next()
            val expired = segment.endedAtMs <= cutoff
            val overLimit = segments.size > maxSegments
            if ((expired || overLimit) &&
                segment.file.canonicalPath !in protectedPaths
            ) {
                segment.file.delete()
                iterator.remove()
            }
        }
    }
}
