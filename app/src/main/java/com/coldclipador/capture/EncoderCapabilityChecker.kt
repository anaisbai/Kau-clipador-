package com.coldclipador.capture

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat

/**
 * Checks the device's real AVC encoder limits before a capture session starts.
 * This prevents silently pretending that an unsupported resolution/FPS works.
 */
object EncoderCapabilityChecker {
    data class SupportedEncoder(
        val codecName: String,
        val width: Int,
        val height: Int,
        val frameRate: Int,
        val bitrate: Int,
        val hardwareAccelerated: Boolean
    )

    fun findSupportedAvcEncoder(
        width: Int,
        height: Int,
        frameRate: Int,
        bitrate: Int
    ): SupportedEncoder? {
        require(width > 0 && height > 0 && width % 2 == 0 && height % 2 == 0)
        require(frameRate in 1..240)
        require(bitrate > 0)

        val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            .codecInfos
            .asSequence()
            .filter { it.isEncoder }
            .filter { info ->
                info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) }
            }
            .sortedByDescending { it.isHardwareAccelerated }

        for (info in candidates) {
            val capabilities = try {
                info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
            } catch (_: IllegalArgumentException) {
                null
            } ?: continue

            // MediaProjection feeds the encoder through an input Surface.
            if (MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface !in capabilities.colorFormats) {
                continue
            }
            val video = capabilities.videoCapabilities ?: continue

            if (width % video.widthAlignment != 0 ||
                height % video.heightAlignment != 0
            ) continue

            if (bitrate !in video.bitrateRange) continue

            // Check the exact requested size and frame rate. A codec's broad
            // advertised range is not enough: mobile encoders can have narrower
            // limits at 720p/1080p and 60 FPS.
            val supported = try {
                val rateRange = video.getSupportedFrameRatesFor(width, height)
                frameRate.toDouble() in rateRange &&
                    video.areSizeAndRateSupported(width, height, frameRate.toDouble())
            } catch (_: IllegalArgumentException) {
                false
            }

            if (supported) {
                return SupportedEncoder(
                    codecName = info.name,
                    width = width,
                    height = height,
                    frameRate = frameRate,
                    bitrate = bitrate,
                    hardwareAccelerated = info.isHardwareAccelerated
                )
            }
        }
        return null
    }
}
