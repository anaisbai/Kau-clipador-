package com.coldclipador.capture

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Writes a continuous sequence of independently finalized MP4 segments from
 * one encoder stream. PTS values are kept unchanged across segment boundaries.
 * A segment is published to the callback only after MediaMuxer.stop succeeds.
 */
class RollingMp4SegmentWriter(
    private val directory: File,
    private val segmentDurationUs: Long = 5_000_000L,
    private val onSegmentFinalized: (SegmentRingBuffer.Segment) -> Unit
) {
    private var format: MediaFormat? = null
    private var muxer: MediaMuxer? = null
    private var track = -1
    private var segmentFile: File? = null
    private var segmentStartUs: Long? = null
    private var segmentEndUs: Long? = null
    private var sequence = 0L
    private var closed = false
    @Volatile private var checkpointRequested = false
    @Volatile private var checkpointLatch: CountDownLatch? = null

    init {
        require(segmentDurationUs >= 1_000_000L)
        check(directory.exists() || directory.mkdirs()) { "Cannot create rolling segment directory" }
    }

    @Synchronized
    fun start(outputFormat: MediaFormat) {
        check(format == null && !closed) { "Rolling writer already started or closed" }
        // Keep the codec-provided output format, including AVC codec-specific data.
        format = outputFormat
        openSegment()
    }

    @Synchronized
    fun write(buffer: java.nio.ByteBuffer, info: MediaCodec.BufferInfo) {
        check(!closed && muxer != null) { "Rolling writer is not active" }
        if (info.size <= 0 || info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) return
        val pts = info.presentationTimeUs
        val start = segmentStartUs
        if (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0 &&
            (checkpointRequested || (start != null && pts - start >= segmentDurationUs))
        ) {
            finalizeSegment()
            openSegment()
            if (checkpointRequested) {
                checkpointRequested = false
                checkpointLatch?.countDown()
                checkpointLatch = null
            }
        }
        val target = muxer ?: error("Segment muxer unavailable")
        val trackIndex = track
        val copy = MediaCodec.BufferInfo().apply {
            set(info.offset, info.size, info.presentationTimeUs, info.flags)
        }
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        target.writeSampleData(trackIndex, buffer, copy)
        if (segmentStartUs == null) segmentStartUs = pts
        segmentEndUs = pts
    }

    /** Finalize at the next keyframe so exports include the freshest complete segment. */
    fun checkpointAtNextKeyFrame(timeoutMs: Long = 3_000L): Boolean {
        val latch = CountDownLatch(1)
        checkpointLatch = latch
        checkpointRequested = true
        val completed = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        if (!completed) {
            checkpointRequested = false
            checkpointLatch = null
        }
        return completed
    }

    @Synchronized
    fun finish() {
        if (closed) return
        closed = true
        finalizeSegment()
    }

    private fun openSegment() {
        val outputFormat = format ?: error("Output format not set")
        val file = File(directory, "retro_${System.currentTimeMillis()}_${sequence++}.mp4")
        val next = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val nextTrack = next.addTrack(outputFormat)
            next.start()
            muxer = next
            track = nextTrack
            segmentFile = file
            segmentStartUs = null
            segmentEndUs = null
        } catch (error: Exception) {
            try { next.release() } catch (_: Exception) { }
            file.delete()
            throw error
        }
    }

    private fun finalizeSegment() {
        val active = muxer ?: return
        val file = segmentFile
        val start = segmentStartUs
        val end = segmentEndUs
        var finalized = false
        try {
            active.stop()
            finalized = true
        } finally {
            try { active.release() } catch (_: Exception) { }
            muxer = null
            track = -1
            segmentFile = null
            segmentStartUs = null
            segmentEndUs = null
        }
        if (finalized && file != null && start != null && end != null && end > start && file.length() > 0L) {
            onSegmentFinalized(
                SegmentRingBuffer.Segment(file, start / 1_000L, end / 1_000L + 1L)
            )
        } else {
            file?.delete()
        }
    }
}
