package com.coldclipador.capture

import java.io.File

/**
 * Bounded index for finalized MP4 segments. The encoder/muxer is responsible
 * for writing complete segments before addSegment() is called.
 */
class SegmentRingBuffer(
    private val directory: File,
    private val retentionSeconds: Int,
    private val maxSegments: Int = 512
) {
    data class Segment(val file: File, val startedAtMs: Long, val endedAtMs: Long) {
        init { require(endedAtMs > startedAtMs) }
    }

    private val lock = Any()
    private val segments = mutableListOf<Segment>()
    private val protectedPaths = mutableMapOf<String, Int>()

    init {
        require(retentionSeconds > 0)
        require(maxSegments in 1..512)
        if (!directory.exists()) {
            check(directory.mkdirs() || directory.isDirectory) {
                "Não foi possível criar a pasta temporária dos clipes."
            }
        }
    }

    /** Register only a completed, non-empty segment. */
    fun addSegment(segment: Segment) = synchronized(lock) {
        require(segment.file.isFile && segment.file.length() > 0L) {
            "O segmento precisa estar finalizado e não vazio"
        }
        segments.removeAll { it.file.canonicalPath == segment.file.canonicalPath }
        segments.add(segment)
        segments.sortBy { it.startedAtMs }
        pruneLocked(segment.endedAtMs)
    }

    /** Acquire a stable snapshot; call releaseWindow() when export is complete. */
    fun acquireWindow(nowMs: Long, durationSeconds: Int): List<Segment> =
        synchronized(lock) {
            require(durationSeconds > 0)
            pruneLocked(nowMs)
            val fromMs = nowMs - durationSeconds * 1_000L
            val selected = segments.filter {
                it.endedAtMs > fromMs && it.startedAtMs < nowMs
            }
            selected.forEach {
                val path = it.file.canonicalPath
                protectedPaths[path] = (protectedPaths[path] ?: 0) + 1
            }
            selected
        }

    fun releaseWindow(snapshot: List<Segment>) = synchronized(lock) {
        snapshot.forEach {
            val path = it.file.canonicalPath
            val count = protectedPaths[path] ?: 0
            if (count <= 1) protectedPaths.remove(path) else protectedPaths[path] = count - 1
        }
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
            val path = segment.file.canonicalPath
            if ((expired || overLimit) && path !in protectedPaths) {
                // Keep failed deletions indexed so a later prune can retry.
                if (!segment.file.exists() || segment.file.delete()) {
                    iterator.remove()
                }
            }
        }
    }
}
