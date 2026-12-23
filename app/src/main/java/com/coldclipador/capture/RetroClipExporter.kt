package com.coldclipador.capture

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/** Remuxes finalized video+AAC segments into one synchronized retroactive MP4. */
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
        var started = false
        val outputTracksByMime = linkedMapOf<String, Int>()
        val zeroUs = ordered.first().baseUs
        val lastPtsByTrack = mutableMapOf<Int, Long>()
        try {
            ordered.forEachIndexed { segmentIndex, segment ->
                require(segment.file.isFile && segment.file.length() > 0L) {
                    "Um segmento do buffer não está disponível."
                }
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(segment.file.absolutePath)
                    val selectedTracks = (0 until extractor.trackCount).mapNotNull { trackIndex ->
                        val format = extractor.getTrackFormat(trackIndex)
                        val mime = format.getString(MediaFormat.KEY_MIME) ?: return@mapNotNull null
                        if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                            Triple(trackIndex, mime, format)
                        } else null
                    }
                    require(selectedTracks.any { it.second.startsWith("video/") }) {
                        "Segmento sem trilha de vídeo"
                    }
                    require(selectedTracks.any { it.second.startsWith("audio/") }) {
                        "Segmento sem trilha de áudio AAC"
                    }

                    if (muxer == null) {
                        output.parentFile?.let { check(it.exists() || it.mkdirs()) }
                        muxer = MediaMuxer(
                            output.absolutePath,
                            MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
                        )
                        selectedTracks.forEach { (_, mime, format) ->
                            check(mime !in outputTracksByMime) { "Trilha duplicada no segmento" }
                            outputTracksByMime[mime] = muxer!!.addTrack(format)
                        }
                        muxer!!.start()
                        started = true
                    } else {
                        selectedTracks.forEach { (_, mime, _) ->
                            require(mime in outputTracksByMime) {
                                "As trilhas de áudio/vídeo mudaram entre segmentos"
                            }
                        }
                    }

                    selectedTracks.forEach { (trackIndex, _, _) -> extractor.selectTrack(trackIndex) }
                    if (segmentIndex == 0) {
                        extractor.seekTo(
                            (outputStartUs - segment.baseUs).coerceAtLeast(0L),
                            MediaExtractor.SEEK_TO_PREVIOUS_SYNC
                        )
                    }
                    val maxInput = selectedTracks.maxOf { (_, _, format) ->
                        if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                            format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceAtLeast(256 * 1024)
                        } else 4 * 1024 * 1024
                    }
                    val buffer = ByteBuffer.allocateDirect(maxInput)
                    val info = MediaCodec.BufferInfo()
                    while (true) {
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) break
                        val captureUs = segment.baseUs + extractor.sampleTime
                        if (captureUs > outputEndUs) break
                        val sourceTrack = extractor.sampleTrackIndex
                        val mime = selectedTracks.first { it.first == sourceTrack }.second
                        val flags = if (mime.startsWith("video/") &&
                            extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                        ) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        // One continuous timeline, always moving forward on each track.
                        val track = outputTracksByMime.getValue(mime)
                        val relativeUs = (captureUs - zeroUs).coerceAtLeast(0L)
                        val pts = maxOf(relativeUs, (lastPtsByTrack[track] ?: -1L) + 1L)
                        lastPtsByTrack[track] = pts
                        info.set(0, size, pts, flags)
                        muxer!!.writeSampleData(track, buffer, info)
                        extractor.advance()
                        buffer.clear()
                    }
                } finally {
                    extractor.release()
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
}
