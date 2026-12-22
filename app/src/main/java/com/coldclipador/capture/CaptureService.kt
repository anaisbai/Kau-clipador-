package com.coldclipador.capture

import android.app.Service
import android.content.Intent
import android.os.IBinder

/**
 * Foreground capture-service entry point.
 * The MediaProjection/MediaCodec pipeline and rolling buffer are not yet implemented.
 */
class CaptureService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
}
