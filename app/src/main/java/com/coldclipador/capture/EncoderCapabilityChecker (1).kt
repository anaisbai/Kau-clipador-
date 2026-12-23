package com.coldclipador.capture

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat

/**
 * Picks an AVC encoder for EXACTLY the chosen size, FPS and bitrate. Nothing is lowered:
 * the capability table is not trusted to refuse, each encoder is really configured.
 */
object EncoderCapabilityChecker {
    data class SupportedEncoder(
        val codecName: String,
        val width: Int,
        val height: Int,
        val frameRate: Int,
        val bitrate: Int,
        val constantBitrate: Boolean,
        /** Upper limit the device declares; above it the chip may deliver less. */
        val declaredMaxBitrate: Int,
        val hardwareAccelerated: Boolean
    )

    /** Same format for the trial and for the real recording. */
    fun videoFormat(
        width: Int,
        height: Int,
        frameRate: Int,
        bitrate: Int,
        constantBitrate: Boolean
    ): MediaFormat =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            if (constantBitrate) {
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            }
            setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
        }

    /**
     * Hardware encoders are tried first. All [widths] keep the chosen [height]
     * (screen aspect ratio first, then 16:9). Returns null when every encoder refuses.
     */
    fun findForcedAvcEncoder(
        widths: List<Int>,
        height: Int,
        frameRate: Int,
        bitrate: Int
    ): SupportedEncoder? {
        val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            .codecInfos
            .filter { info ->
                info.isEncoder &&
                    info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) }
            }
            .sortedByDescending { it.isHardwareAccelerated }

        for (info in candidates) {
            val capabilities = try {
                info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
            } catch (_: IllegalArgumentException) {
                continue
            }
            // MediaProjection feeds the encoder through an input Surface.
            if (MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface !in capabilities.colorFormats) {
                continue
            }
            val declaredMax = capabilities.videoCapabilities?.bitrateRange?.upper ?: Int.MAX_VALUE
            for (width in widths) {
                for (constant in listOf(true, false)) {
                    if (accepts(info.name, videoFormat(width, height, frameRate, bitrate, constant))) {
                        return SupportedEncoder(
                            codecName = info.name,
                            width = width,
                            height = height,
                            frameRate = frameRate,
                            bitrate = bitrate,
                            constantBitrate = constant,
                            declaredMaxBitrate = declaredMax,
                            hardwareAccelerated = info.isHardwareAccelerated
                        )
                    }
                }
            }
        }
        return null
    }

    private fun accepts(codecName: String, format: MediaFormat): Boolean {
        var codec: MediaCodec? = null
        return try {
            val trial = MediaCodec.createByCodecName(codecName)
            codec = trial
            trial.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            trial.createInputSurface().release()
            true
        } catch (_: Exception) {
            false
        } finally {
            try { codec?.release() } catch (_: Exception) { }
        }
    }
}
