package com.coldclipador.capture

import java.io.File

/**
 * Bounded index for finalized MP4 segments. This class does not encode video;
 * the capture pipeline must close each muxer before registering its segment.
 */
class SegmentRingBuffer(
    private val directory: File,
    private val retentionSeconds: Int,
    private val maxSegments: Int = 512
) {
    data class Segment(
        val file: File,
        val startedAtMs: Long,
        val endedAtMs: Long,
        /** Capture-clock time of the file's zero: MediaMuxer restarts timestamps in every file. */
        val baseUs: Long = startedAtMs * 1_000L
    ) {
        init { require(endedAtMs > startedAtMs) }
    }

    data class Gap(val after: Segment, val before: Segment, val durationMs: Long)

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

    /** Register only a completed, non-empty segment. Timestamps must use one monotonic clock. */
    fun addSegment(segment: Segment) = synchronized(lock) {
        require(segment.file.isFile && segment.file.length() > 0L) {
            "O segmento precisa estar finalizado e não vazio"
        }
        segments.removeAll { it.file.canonicalPath == segment.file.canonicalPath }
        segments.add(segment)
        segments.sortBy { it.startedAtMs }
        pruneLocked(segment.endedAtMs)
    }

    /** Acquire a stable snapshot; call releaseWindow() exactly once when export completes. */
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

    /**
     * Acquire a window only when finalized segments cover the requested timeline.
     * Returns an empty list rather than silently exporting a short clip when the
     * buffer is still warming up or a segment is missing. toleranceMs permits
     * small boundary jitter between independently finalized segments.
     */
    fun acquireCompleteWindow(
        nowMs: Long,
        durationSeconds: Int,
        toleranceMs: Long = 100L
    ): List<Segment> = synchronized(lock) {
        require(durationSeconds > 0)
        require(toleranceMs >= 0L)
        pruneLocked(nowMs)
        val fromMs = nowMs - durationSeconds * 1_000L
        val selected = segments.filter {
            it.endedAtMs > fromMs && it.startedAtMs < nowMs
        }.sortedBy { it.startedAtMs }

        if (selected.isEmpty()) return@synchronized emptyList()
        if (selected.first().startedAtMs > fromMs + toleranceMs) {
            return@synchronized emptyList()
        }
        if (selected.last().endedAtMs < nowMs - toleranceMs) {
            return@synchronized emptyList()
        }
        if (selected.zipWithNext().any { (previous, next) ->
                next.startedAtMs - previous.endedAtMs > toleranceMs
            }) {
            return@synchronized emptyList()
        }

        selected.forEach {
            val path = it.file.canonicalPath
            protectedPaths[path] = (protectedPaths[path] ?: 0) + 1
        }
        selected
    }

    /** Pass a timestamp from the same monotonic clock used for segment timestamps. */
    fun releaseWindow(snapshot: List<Segment>, nowMs: Long) = synchronized(lock) {
        snapshot.forEach {
            val path = it.file.canonicalPath
            val count = protectedPaths[path] ?: 0
            if (count <= 1) protectedPaths.remove(path) else protectedPaths[path] = count - 1
        }
        pruneLocked(nowMs)
    }

    /** Reports timeline gaps larger than tolerance; it cannot detect missing frames inside MP4 files. */
    fun findGaps(toleranceMs: Long = 0L): List<Gap> = synchronized(lock) {
        require(toleranceMs >= 0L)
        segments.zipWithNext().mapNotNull { (previous, next) ->
            val gap = next.startedAtMs - previous.endedAtMs
            if (gap > toleranceMs) Gap(previous, next, gap) else null
        }
    }

    fun latestEndedAtMs(): Long? = synchronized(lock) {
        segments.maxOfOrNull { it.endedAtMs }
    }

    fun count(): Int = synchronized(lock) { segments.size }

    private fun pruneLocked(nowMs: Long) {
        val cutoff = nowMs - retentionSeconds * 1_000L

        // Expired files can occur anywhere in the list if segment durations differ.
        val iterator = segments.iterator()
        while (iterator.hasNext()) {
            val segment = iterator.next()
            if (segment.endedAtMs <= cutoff) {
                val path = segment.file.canonicalPath
                if (path !in protectedPaths &&
                    (!segment.file.exists() || segment.file.delete())
                ) {
                    iterator.remove()
                }
            }
        }

        // When over capacity, remove oldest unprotected segments. If all remaining
        // candidates are protected, temporarily exceed the limit rather than
        // deleting footage that an export is currently reading.
        while (segments.size > maxSegments) {
            // Always retain the newest finalized segment. It is the freshest
            // footage available to the next retroactive export. Among older
            // segments, remove the oldest one that is not protected by an export.
            // If every older segment is protected, allow temporary over-capacity.
            if (segments.size <= 1) break
            val newestIndex = segments.lastIndex
            val removableIndex = (0 until newestIndex).firstOrNull { index ->
                segments[index].file.canonicalPath !in protectedPaths
            } ?: break
            val removable = segments[removableIndex]
            if (removable.file.exists() && !removable.file.delete()) break
            segments.removeAt(removableIndex)
        }
    }
}
