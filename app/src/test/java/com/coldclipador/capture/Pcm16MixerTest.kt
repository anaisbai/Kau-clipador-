package com.coldclipador.capture

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class Pcm16MixerTest {
    @Test
    fun microphoneOnlyPreservesSamples() {
        val mic = shortArrayOf(-20_000, 0, 20_000)
        val output = ShortArray(3)
        Pcm16Mixer.mix(null, mic, output)
        assertArrayEquals(mic, output)
    }

    @Test
    fun internalAndMicrophoneAreMixedWithoutClipping() {
        val internal = shortArrayOf(30_000, -30_000, 10_000)
        val mic = shortArrayOf(30_000, -30_000, -10_000)
        val output = ShortArray(3)
        Pcm16Mixer.mix(internal, mic, output)
        assertArrayEquals(shortArrayOf(30_000, -30_000, 0), output)
    }

    @Test
    fun internalOnlyPreservesSamples() {
        val internal = shortArrayOf(-32_768, 1, 32_767)
        val output = ShortArray(3)
        Pcm16Mixer.mix(internal, null, output)
        assertArrayEquals(internal, output)
    }
}
