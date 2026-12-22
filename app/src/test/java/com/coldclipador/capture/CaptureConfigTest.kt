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

    @Test fun allPresetSizesHaveEvenDimensionsAndPreserveSourceRatio() {
        val sourceWidth = 1600
        val sourceHeight = 720
        listOf(480, 720, 1080, 1440).forEach { shortSide ->
            val (width, height) = CaptureConfig(shortSide = shortSide)
                .landscapeSize(sourceWidth, sourceHeight)
            assertEquals(0, width % 2)
            assertEquals(0, height % 2)
            assertEquals(shortSide, height)
            val sourceRatio = sourceWidth.toDouble() / sourceHeight
            val outputRatio = width.toDouble() / height
            org.junit.Assert.assertEquals(sourceRatio, outputRatio, 0.003)
        }
    }

    @Test fun rejectsZeroDisplayDimensions() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            CaptureConfig().landscapeSize(0, 720)
        }
    }

    @Test fun keepsLandscapeAspectRatioForLandscapeSource() {
        val config = CaptureConfig(shortSide = 720)
        val size = config.landscapeSize(2400, 1080)
        assertEquals(1600, size.first)
        assertEquals(720, size.second)
    }

    @Test fun rejectsInvalidResolutionAndFrameRate() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            CaptureConfig(shortSide = 900)
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            CaptureConfig(frameRate = 45)
        }
    }

    @Test fun rejectsBitrateOutsideConfiguredSafetyRange() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            CaptureConfig(videoBitrate = 999_999)
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            CaptureConfig(videoBitrate = 100_000_001)
        }
    }

    @Test fun acceptsBitrateAtBothEndsOfFourToOneHundredMbpsRange() {
        assertEquals(4_000_000, CaptureConfig(videoBitrate = 4_000_000).videoBitrate)
        assertEquals(100_000_000, CaptureConfig(videoBitrate = 100_000_000).videoBitrate)
    }

    @Test fun rejectsSavedClipLimitOutsideOneToOneHundred() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            CaptureConfig(maxSavedClips = 0)
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            CaptureConfig(maxSavedClips = 101)
        }
    }
}
