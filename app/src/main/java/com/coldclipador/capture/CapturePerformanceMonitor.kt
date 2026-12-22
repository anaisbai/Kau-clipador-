package com.coldclipador.capture

/**
 * Lightweight encoder-output telemetry. It measures encoded presentation
 * timestamps, not game FPS or compositor frame drops; device testing is still
 * required to measure gameplay impact.
 */
class CapturePerformanceMonitor(private val targetFps: Int) {
    data class Snapshot(
        val encodedFrames: Long,
        val elapsedUs: Long,
        val averageFps: Double,
        val maxFrameGapUs: Long,
        val gapsOverOneFrame: Long
    )

    private var firstPtsUs: Long? = null
    private var lastPtsUs: Long? = null
    private var maxGapUs = 0L
    private var largeGaps = 0L
    private var frames = 0L

    init { require(targetFps in 1..240) }

    @Synchronized
    fun onEncodedFrame(presentationTimeUs: Long) {
        val previous = lastPtsUs
        if (firstPtsUs == null) firstPtsUs = presentationTimeUs
        if (previous != null && presentationTimeUs > previous) {
            val gap = presentationTimeUs - previous
            if (gap > maxGapUs) maxGapUs = gap
            if (gap > 1_000_000L / targetFps * 1.5) largeGaps++
        }
        lastPtsUs = presentationTimeUs
        frames++
    }

    @Synchronized
    fun snapshot(): Snapshot {
        val first = firstPtsUs
        val last = lastPtsUs
        val elapsed = if (first != null && last != null && last > first) last - first else 0L
        val fps = if (elapsed > 0L) (frames - 1).coerceAtLeast(0) * 1_000_000.0 / elapsed else 0.0
        return Snapshot(frames, elapsed, fps, maxGapUs, largeGaps)
    }
}
