package com.coldclipador.capture

enum class ClipDuration(val seconds: Int) {
    SECONDS_30(30), SECONDS_60(60), MINUTES_2(120), MINUTES_5(300)
}

enum class AudioMode {
    INTERNAL, MICROPHONE, INTERNAL_AND_MICROPHONE
}

/**
 * Stored capture preferences. Device codec support must be queried before
 * starting; selecting a profile does not guarantee the hardware can encode it.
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
        require(videoBitrate in 1_000_000..80_000_000) { "Bitrate fora do intervalo seguro" }
        require(maxSavedClips in 1..100) { "O limite deve ficar entre 1 e 100 clipes" }
    }

    /** Standard 16:9 landscape output sizes for 480p, 720p, 1080p and 2K. */
    fun landscapeSize(displayWidth: Int, displayHeight: Int): Pair<Int, Int> {
        require(displayWidth > 0 && displayHeight > 0)
        val width = when (shortSide) {
            480 -> 854
            720 -> 1280
            1080 -> 1920
            1440 -> 2560
            else -> error("Resolução não reconhecida")
        }
        return width to shortSide
    }
}
