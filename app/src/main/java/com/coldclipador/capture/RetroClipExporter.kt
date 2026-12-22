package com.coldclipador.capture

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * Remuxes a complete set of finalized rolling video segments into one MP4.
 * The first segment begins at a keyframe, so the exported clip remains decodable.
 * The leading GOP may make the result slightly longer than the requested window.
 */
class RetroClipExporter {
    fun export(
        segments: List<SegmentRingBuffer.Segment>,
        startTimeMs: Long,
        endTimeMs: Long,
        output: File
    ): File {
        require(segments.isNotEmpty()) { "Buffer ainda não contém um período completo." }
        val ordered = segments.sortedBy { it.startedAtMs }
        val outputStartUs = startTimeMs * 1_000L
        val outputEndUs = endTimeMs * 1_000L
        require(outputEndUs > outputStartUs)

        var muxer: MediaMuxer? = null
        var outputTrack = -1
        var started = false
        try {
            ordered.forEachIndexed { index, segment ->
                require(segment.file.isFile && segment.file.length() > 0L) {
                    "Um segmento do buffer não está disponível."
                }
                MediaExtractor().useExtractor { extractor ->
                    extractor.setDataSource(segment.file.absolutePath)
                    val track = (0 until extractor.trackCount).firstOrNull { trackIndex ->
                        extractor.getTrackFormat(trackIndex).getString(MediaFormat.KEY_MIME)
                            ?.startsWith("video/") == true
                    } ?: error("Segmento sem trilha de vídeo")
                    val format = extractor.getTrackFormat(track)
                    if (muxer == null) {
                        output.parentFile?.let { check(it.exists() || it.mkdirs()) }
                        muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                        outputTrack = muxer!!.addTrack(format)
                        muxer!!.start()
                        started = true
                    }
                    extractor.selectTrack(track)
                    if (index == 0) {
                        // Seek to the closest preceding sync frame; this trims most of
                        // the segment lead-in while preserving a decodable first GOP.
                        extractor.seekTo(outputStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    }
                    val maxInput = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceAtLeast(256 * 1024)
                    } else {
                        4 * 1024 * 1024
                    }
                    val buffer = ByteBuffer.allocateDirect(maxInput)
                    val info = MediaCodec.BufferInfo()
                    while (true) {
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) break
                        val pts = extractor.sampleTime
                        if (pts > outputEndUs) break
                        // Keep the first segment's leading keyframe/GOP. Later
                        // segments start at keyframes and are copied in timestamp order.
                        val codecFlags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                            MediaCodec.BUFFER_FLAG_KEY_FRAME
                        } else {
                            0
                        }
                        info.set(0, size, pts, codecFlags)
                        muxer!!.writeSampleData(outputTrack, buffer, info)
                        extractor.advance()
                        buffer.clear()
                    }
                }
            }
            check(started) { "Nenhum quadro foi exportado." }
            muxer!!.stop()
            muxer.release()
            muxer = null
            check(output.isFile && output.length() > 0L) { "Arquivo exportado vazio." }
            return output
        } catch (error: Exception) {
            output.delete()
            throw error
        } finally {
            try { muxer?.release() } catch (_: Exception) { }
        }
    }

    private inline fun <T> MediaExtractor.useExtractor(block: (MediaExtractor) -> T): T {
        try { return block(this) } finally { release() }
    }
}
