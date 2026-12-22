package com.coldclipador.capture

import org.junit.Assert.assertEquals
import org.junit.Test

class CaptureConfigTest {
    @Test fun keepsLandscapeAspectRatioForPortraitSource() {
        val config = CaptureConfig(shortSide = 480)
        val size = config.landscapeSize(1080, 2400)
        assertEquals(1066, size.first)
        assertEquals(480, size.second)
    }

    @Test fun keepsLandscapeAspectRatioForLandscapeSource() {
        val config = CaptureConfig(shortSide = 720)
        val size = config.landscapeSize(2400, 1080)
        assertEquals(1600, size.first)
        assertEquals(720, size.second)
    }
}
