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
            CaptureConfig(videoBitrate = 80_000_001)
        }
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


class CaptureSessionStateTest {
    @Test fun manualSessionCanPauseResumeAndStop() {
        val session = CaptureSessionState()
        session.begin(CaptureSessionState.Mode.MANUAL)
        session.markReady()
        assertEquals(CaptureSessionState.State.MANUAL_RECORDING, session.state())
        session.pauseManual()
        assertEquals(CaptureSessionState.State.MANUAL_PAUSED, session.state())
        session.resumeManual()
        assertEquals(CaptureSessionState.State.MANUAL_RECORDING, session.state())
        session.stop()
        session.finishStop()
        assertEquals(CaptureSessionState.State.IDLE, session.state())
        org.junit.Assert.assertNull(session.mode())
    }

    @Test fun clipBufferRejectsManualPauseAndResume() {
        val session = CaptureSessionState()
        session.begin(CaptureSessionState.Mode.CLIP_BUFFER)
        session.markReady()
        assertEquals(CaptureSessionState.State.BUFFERING, session.state())
        org.junit.Assert.assertThrows(IllegalStateException::class.java) { session.pauseManual() }
        org.junit.Assert.assertThrows(IllegalStateException::class.java) { session.resumeManual() }
    }

    @Test fun sessionCannotRestartBeforeResourcesAreReleased() {
        val session = CaptureSessionState()
        session.begin(CaptureSessionState.Mode.MANUAL)
        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            session.begin(CaptureSessionState.Mode.CLIP_BUFFER)
        }
        session.markReady()
        session.stop()
        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            session.begin(CaptureSessionState.Mode.CLIP_BUFFER)
        }
        session.finishStop()
        session.requireConfigurable()
        session.begin(CaptureSessionState.Mode.CLIP_BUFFER)
        session.markReady()
        assertEquals(CaptureSessionState.State.BUFFERING, session.state())
    }

    @Test fun invalidLifecycleTransitionsAreRejected() {
        val session = CaptureSessionState()
        org.junit.Assert.assertThrows(IllegalStateException::class.java) { session.markReady() }
        org.junit.Assert.assertThrows(IllegalStateException::class.java) { session.pauseManual() }
        org.junit.Assert.assertThrows(IllegalStateException::class.java) { session.resumeManual() }
        org.junit.Assert.assertThrows(IllegalStateException::class.java) { session.stop() }
        org.junit.Assert.assertThrows(IllegalStateException::class.java) { session.finishStop() }
    }
}
