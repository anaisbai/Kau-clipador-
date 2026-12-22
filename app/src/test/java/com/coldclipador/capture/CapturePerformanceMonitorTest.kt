package com.coldclipador.capture

import org.junit.Assert.assertEquals
import org.junit.Test

class CapturePerformanceMonitorTest {
    @Test fun estimatesOutputFrameRateFromPresentationTimestamps() {
        val monitor = CapturePerformanceMonitor(targetFps = 60)
        repeat(61) { index -> monitor.onEncodedFrame(index * 16_667L) }
        val result = monitor.snapshot()
        assertEquals(61L, result.encodedFrames)
        assertEquals(60.0, result.averageFps, 0.1)
        assertEquals(0L, result.gapsOverOneFrame)
    }

    @Test fun countsLargeTimestampGapsWithoutChangingFrameCount() {
        val monitor = CapturePerformanceMonitor(targetFps = 60)
        listOf(0L, 16_667L, 33_334L, 100_000L, 116_667L).forEach(monitor::onEncodedFrame)
        val result = monitor.snapshot()
        assertEquals(5L, result.encodedFrames)
        assertEquals(1L, result.gapsOverOneFrame)
        assertEquals(66_666L, result.maxFrameGapUs)
    }
}
