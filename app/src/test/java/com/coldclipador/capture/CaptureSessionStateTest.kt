package com.coldclipador.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CaptureSessionStateTest {
    @Test fun clipModeMovesThroughBufferingAndStop() {
        val session = CaptureSessionState()
        session.begin(CaptureSessionState.Mode.CLIP_BUFFER)
        session.markReady()
        assertEquals(CaptureSessionState.State.BUFFERING, session.state())
        assertThrows(IllegalStateException::class.java) { session.requireConfigurable() }
        session.stop()
        session.finishStop()
        assertEquals(CaptureSessionState.State.IDLE, session.state())
        session.requireConfigurable()
    }

    @Test fun manualModeCanPauseAndResume() {
        val session = CaptureSessionState()
        session.begin(CaptureSessionState.Mode.MANUAL)
        session.markReady()
        session.pauseManual()
        assertEquals(CaptureSessionState.State.MANUAL_PAUSED, session.state())
        session.resumeManual()
        assertEquals(CaptureSessionState.State.MANUAL_RECORDING, session.state())
    }

    @Test fun cannotStartTwoSessions() {
        val session = CaptureSessionState()
        session.begin(CaptureSessionState.Mode.MANUAL)
        assertThrows(IllegalStateException::class.java) {
            session.begin(CaptureSessionState.Mode.CLIP_BUFFER)
        }
    }
}
