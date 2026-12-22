package com.coldclipador.capture

/**
 * User-selected capture configuration. Values are preferences, not promises
 * that every device encoder supports the selected profile.
 */
enum class ClipDuration(val seconds: Int) {
    SECONDS_30(30), SECONDS_60(60), MINUTES_2(120), MINUTES_5(300)
}

enum class AudioMode {
    INTERNAL, MICROPHONE, INTERNAL_AND_MICROPHONE
}

data class CaptureConfig(
    val shortSide: Int = 480,
    val frameRate: Int = 30,
    val videoBitrate: Int = 4_000_000,
    val clipDuration: ClipDuration = ClipDuration.SECONDS_30,
    val audioMode: AudioMode = AudioMode.INTERNAL,
    val maxSavedClips: Int = 100
) {
    init {
        require(shortSide in setOf(480, 720, 1080, 1440)) {
            "Resolução não reconhecida"
        }
        require(frameRate in setOf(30, 60)) { "FPS não suportado pela configuração" }
        require(videoBitrate in 1_000_000..80_000_000) { "Bitrate fora do intervalo seguro" }
        require(maxSavedClips in 1..100) { "O limite deve ficar entre 1 e 100 clipes" }
    }

    /**
     * Computes landscape output dimensions while preserving a landscape canvas.
     * The encoder capability check must still be performed before starting.
     */
    fun landscapeSize(displayWidth: Int, displayHeight: Int): Pair<Int, Int> {
        require(displayWidth > 0 && displayHeight > 0)
        val longSide = maxOf(displayWidth, displayHeight)
        val shortDisplaySide = minOf(displayWidth, displayHeight)
        val targetLong = (shortSide * longSide.toFloat() / shortDisplaySide)
            .toInt()
            .coerceAtLeast(shortSide)
        return targetLong to shortSide
    }
}
