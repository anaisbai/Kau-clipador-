package com.coldclipador.capture

enum class ClipDuration(val seconds: Int) {
    SECONDS_30(30), SECONDS_60(60), MINUTES_2(120), MINUTES_5(300)
}

enum class AudioMode {
    INTERNAL, MICROPHONE, INTERNAL_AND_MICROPHONE
}

/**
 * Preferences only: the actual codec, FPS and bitrate must be checked against
 * the device's MediaCodec capabilities before a capture session is started.
 */
data class CaptureConfig(
    val shortSide: Int = 480,
    val frameRate: Int = 30,
    val videoBitrate: Int = 4_000_000,
    val clipDuration: ClipDuration = ClipDuration.SECONDS_30,
    val audioMode: AudioMode = AudioMode.INTERNAL,
    val maxSavedClips: Int = 100
) {
    init {
        require(shortSide in setOf(480, 720, 1080, 1440)) { "Resolução não reconhecida" }
        require(frameRate in setOf(30, 60)) { "FPS não suportado pela configuração" }
        require(videoBitrate in 4_000_000..100_000_000) { "Bitrate deve ficar entre 4 e 100 Mbps" }
        require(maxSavedClips in 1..100) { "O limite deve ficar entre 1 e 100 clipes" }
    }

    /**
     * Keeps the screen's real aspect ratio and produces even dimensions,
     * avoiding portrait/landscape distortion. shortSide represents the
     * selected output's shorter dimension (480p/720p/1080p/1440p).
     */
    fun landscapeSize(displayWidth: Int, displayHeight: Int): Pair<Int, Int> {
        require(displayWidth > 0 && displayHeight > 0)
        val sourceLong = maxOf(displayWidth, displayHeight)
        val sourceShort = minOf(displayWidth, displayHeight)
        val targetLong = (shortSide.toDouble() * sourceLong / sourceShort)
            .toInt()
            .let { if (it % 2 == 0) it else it - 1 }
            .coerceAtLeast(shortSide)
        val targetShort = if (shortSide % 2 == 0) shortSide else shortSide - 1
        return targetLong to targetShort
    }
}
