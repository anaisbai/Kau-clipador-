package com.coldclipador.capture

/** Small allocation-free PCM16 mixer used by the audio input thread. */
internal object Pcm16Mixer {
    fun mix(playback: ShortArray?, microphone: ShortArray?, output: ShortArray) {
        require(playback == null || playback.size >= output.size)
        require(microphone == null || microphone.size >= output.size)
        for (index in output.indices) {
            val value = when {
                playback != null && microphone != null ->
                    playback[index].toInt() / 2 + microphone[index].toInt() / 2
                playback != null -> playback[index].toInt()
                microphone != null -> microphone[index].toInt()
                else -> 0
            }
            output[index] = value.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }
}
