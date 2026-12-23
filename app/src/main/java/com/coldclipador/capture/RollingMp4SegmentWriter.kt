package com.coldclipador.capture

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Writes finalized, keyframe-aligned MP4 segments containing synchronized video and AAC tracks. */
class RollingMp4SegmentWriter(
    private val directory: File,
    private val segmentDurationUs: Long = 5_000_000L,
    private val onSegmentFinalized: (SegmentRingBuffer.Segment) -> Unit
) {
    private var videoFormat: MediaFormat? = null
    private var audioFormat: MediaFormat? = null
    private var muxer: MediaMuxer? = null
    private var videoTrack = -1
    private var audioTrack = -1
    private var segmentFile: File? = null
    private var segmentStartUs: Long? = null
    private var segmentEndUs: Long? = null
    private var segmentBaseUs: Long? = null
    private var sequence = 0L
    private var closed = false
    @Volatile private var checkpointRequested = false
    @Volatile private var checkpointRotationsRemaining = 0
    @Volatile private var checkpointLatch: CountDownLatch? = null

    init {
        require(segmentDurationUs >= 1_000_000L)
        check(directory.exists() || directory.mkdirs()) { "Cannot create rolling segment directory" }
    }

    @Synchronized
    fun start(videoOutputFormat: MediaFormat, audioOutputFormat: MediaFormat) {
        check(videoFormat == null && !closed) { "Rolling writer already started or closed" }
        videoFormat = videoOutputFormat
        audioFormat = audioOutputFormat
        openSegment()
    }

    @Synchronized
    fun writeVideo(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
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
                checkpointRotationsRemaining--
                if (checkpointRotationsRemaining <= 0) {
                    checkpointRequested = false
                    checkpointLatch?.countDown()
                    checkpointLatch = null
                }
            }
        }
        writeSample(videoTrack, buffer, info)
        if (segmentStartUs == null) segmentStartUs = pts
        segmentEndUs = pts
    }

    @Synchronized
    fun writeAudio(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (info.size <= 0 || info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) return
        check(!closed && muxer != null) { "Rolling writer is not active" }
        writeSample(audioTrack, buffer, info)
    }

    private fun writeSample(trackIndex: Int, buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        val copy = MediaCodec.BufferInfo().apply {
            set(info.offset, info.size, info.presentationTimeUs, info.flags)
        }
        segmentBaseUs = minOf(segmentBaseUs ?: info.presentationTimeUs, info.presentationTimeUs)
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        (muxer ?: error("Segment muxer unavailable")).writeSampleData(trackIndex, buffer, copy)
    }

    /** Finalize at the next video keyframe so the snapshot has a fresh segment boundary. */
    fun checkpointAtNextKeyFrame(timeoutMs: Long = 12_000L): Boolean {
        val latch = CountDownLatch(1)
        checkpointLatch = latch
        checkpointRotationsRemaining = 2
        checkpointRequested = true
        val completed = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        if (!completed) {
            checkpointRequested = false
            checkpointRotationsRemaining = 0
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
        val video = videoFormat ?: error("Video output format not set")
        val audio = audioFormat ?: error("Audio output format not set")
        val file = File(directory, "retro_${System.currentTimeMillis()}_${sequence++}.mp4")
        val next = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val nextVideoTrack = next.addTrack(video)
            val nextAudioTrack = next.addTrack(audio)
            next.start()
            muxer = next
            videoTrack = nextVideoTrack
            audioTrack = nextAudioTrack
            segmentFile = file
            segmentStartUs = null
            segmentEndUs = null
            segmentBaseUs = null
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
        val base = segmentBaseUs
        var finalized = false
        try {
            active.stop()
            finalized = true
        } finally {
            try { active.release() } catch (_: Exception) { }
            muxer = null
            videoTrack = -1
            audioTrack = -1
            segmentFile = null
            segmentStartUs = null
            segmentEndUs = null
        }
        if (finalized && file != null && start != null && end != null && end > start && file.length() > 0L) {
            onSegmentFinalized(SegmentRingBuffer.Segment(file, start / 1_000L, end / 1_000L + 1L, base ?: start))
        } else {
            file?.delete()
        }
    }
}
