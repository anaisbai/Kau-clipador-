package com.coldclipador.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.provider.MediaStore
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import java.nio.ByteBuffer
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.WindowManager
import android.view.Gravity
import android.view.View
import android.view.MotionEvent
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.util.Log
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Capture engine: authorized MediaProjection -> AVC surface encoder plus AAC audio -> MP4.
 *
 * The activity must obtain screen-capture consent and RECORD_AUDIO permission before starting
 * this service. Playback capture remains subject to Android's per-app capture policy. The rolling
 * buffer stores finalized audio/video segments and exports only complete requested windows.
 */
class CaptureService : Service() {
    private val stopping = AtomicBoolean(false)
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var muxer: MediaMuxer? = null
    private var drainThread: Thread? = null
    private var outputFile: File? = null
    private var trackIndex = -1
    private var muxerStarted = false
    private var muxerFinalized = false
    private var rollingWriter: RollingMp4SegmentWriter? = null
    private var audioEngine: AudioCaptureEngine? = null
    private var audioTrackIndex = -1
    private var audioMode = AudioMode.INTERNAL
    @Volatile private var audioInputFailed = false
    private var segmentRing: SegmentRingBuffer? = null
    @Volatile private var latestEncodedPtsUs = 0L
    private val retroExporting = AtomicBoolean(false)
    @Volatile private var encoderReachedEos = false
    private var outputWidth = 0
    private var outputHeight = 0
    private var outputFps = 30
    private var overlayManager: WindowManager? = null
    private var overlayView: View? = null
    @Volatile private var manuallyPaused = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCapture()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                pauseManualCapture()
                return START_NOT_STICKY
            }
            ACTION_RESUME -> {
                resumeManualCapture()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                if (projection != null) return START_NOT_STICKY
                audioMode = try { AudioMode.valueOf(intent.getStringExtra(EXTRA_AUDIO_MODE) ?: AudioMode.INTERNAL.name) }
                    catch (_: Exception) { AudioMode.INTERNAL }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val microphoneType = if (
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                        (audioMode == AudioMode.MICROPHONE || audioMode == AudioMode.INTERNAL_AND_MICROPHONE)
                    ) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
                    val foregroundTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or microphoneType
                    startForeground(
                        NOTIFICATION_ID,
                        buildNotification(),
                        foregroundTypes
                    )
                } else {
                    startForeground(NOTIFICATION_ID, buildNotification())
                }
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val resultData = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (resultData == null || resultCode == 0) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                val width = intent.getIntExtra(EXTRA_WIDTH, 0)
                val height = intent.getIntExtra(EXTRA_HEIGHT, 0)
                val fps = intent.getIntExtra(EXTRA_FPS, 30)
                val bitrate = intent.getIntExtra(EXTRA_BITRATE, 4_000_000)
                val codecName = intent.getStringExtra(EXTRA_CODEC_NAME)
                try {
                    require(!codecName.isNullOrBlank()) { "No validated AVC encoder was selected" }
                    startCapture(resultCode, resultData, width, height, fps, bitrate, codecName)
                } catch (error: Exception) {
                    Log.e(TAG, "Unable to start screen capture", error)
                    showServiceMessage("Não foi possível gravar: ${error.message ?: error.javaClass.simpleName}")
                    stopCapture()
                }
            }
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startCapture(
        resultCode: Int,
        resultData: Intent,
        width: Int,
        height: Int,
        fps: Int,
        bitrate: Int,
        codecName: String
    ) {
        require(width >= 2 && height >= 2 && width % 2 == 0 && height % 2 == 0)
        require(fps in 30..60 && bitrate in 4_000_000..100_000_000)
        outputWidth = width
        outputHeight = height
        outputFps = fps

        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val activeProjection = manager.getMediaProjection(resultCode, resultData)
            ?: error("MediaProjection authorization was not granted")
        projection = activeProjection
        audioInputFailed = false
        audioEngine = AudioCaptureEngine(this, activeProjection, audioMode) { error ->
            Log.e(TAG, "Audio capture input failed", error)
            showServiceMessage("Falha na captura de áudio: ${error.message ?: "erro"}")
            audioInputFailed = true
            if (drainThread != null) stopCapture()
        }
        audioEngine!!.start()
        activeProjection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopCapture()
            }
        }, null)

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
        }
        val codec = MediaCodec.createByCodecName(codecName)
        encoder = codec
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = codec.createInputSurface()
        inputSurface = surface
        val recordingDirectory = getExternalFilesDir("recordings")
            ?: error("External recordings directory is unavailable")
        val file = File(recordingDirectory, "coldclip_${System.currentTimeMillis()}.mp4")
        file.parentFile?.let { check(it.exists() || it.mkdirs()) }
        outputFile = file
        muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxerFinalized = false
        encoderReachedEos = false
        codec.start()

        virtualDisplay = activeProjection.createVirtualDisplay(
            "ColdClipador",
            width,
            height,
            resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            null,
            null
        ) ?: error("Could not create virtual display")

        drainThread = Thread({ drainEncoder(codec) }, "ColdClip-MP4-Writer").apply { start() }
        if (audioInputFailed) stopCapture()
        showFloatingControls()
    }

    private fun drainEncoder(codec: MediaCodec) {
        val audioCodec = audioEngine?.encoder ?: error("AAC encoder unavailable")
        val info = MediaCodec.BufferInfo()
        val audioInfo = MediaCodec.BufferInfo()
        var videoFormat: MediaFormat? = null
        var audioFormat: MediaFormat? = null
        var videoEos = false
        var audioEos = false
        var idleAfterStop = 0
        data class PendingSample(val audio: Boolean, val bytes: ByteArray, val pts: Long, val flags: Int)
        val pending = mutableListOf<PendingSample>()
        var pendingBytes = 0
        val performance = CapturePerformanceMonitor(outputFps)

        fun startMuxerIfReady() {
            if (muxerStarted || videoFormat == null || audioFormat == null) return
            trackIndex = muxer!!.addTrack(videoFormat!!)
            audioTrackIndex = muxer!!.addTrack(audioFormat!!)
            muxer!!.start()
            muxerStarted = true
            val segmentDirectory = getExternalFilesDir("retro_segments")
                ?: File(filesDir, "retro_segments")
            segmentDirectory.listFiles()?.forEach { stale ->
                if (stale.isFile && stale.name.startsWith("retro_")) stale.delete()
            }
            val ring = SegmentRingBuffer(segmentDirectory, retentionSeconds = 300, maxSegments = 512)
            segmentRing = ring
            rollingWriter = RollingMp4SegmentWriter(segmentDirectory, segmentDurationUs = 5_000_000L) { segment ->
                ring.addSegment(segment)
                Log.d(TAG, "Retro buffer segment finalized: ${segment.file.name}")
            }.also { it.start(videoFormat!!, audioFormat!!) }
            pending.sortedBy { it.pts }.forEach { sample ->
                val target = if (sample.audio) audioTrackIndex else trackIndex
                val sampleInfo = MediaCodec.BufferInfo().apply {
                    set(0, sample.bytes.size, sample.pts, sample.flags)
                }
                val sampleBuffer = ByteBuffer.allocateDirect(sample.bytes.size).apply {
                    put(sample.bytes)
                    flip()
                }
                muxer!!.writeSampleData(target, sampleBuffer, sampleInfo)
                val rollingInfo = MediaCodec.BufferInfo().apply {
                    set(0, sample.bytes.size, sample.pts, sample.flags)
                }
                if (sample.audio) rollingWriter?.writeAudio(sampleBuffer, rollingInfo)
                else rollingWriter?.writeVideo(sampleBuffer, rollingInfo)
            }
            pending.clear()
            pendingBytes = 0
        }

        fun writeOrQueue(isAudio: Boolean, buffer: ByteBuffer, sampleInfo: MediaCodec.BufferInfo) {
            if (sampleInfo.size <= 0 || sampleInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) return
            if (!muxerStarted) {
                val copy = ByteArray(sampleInfo.size)
                val duplicate = buffer.duplicate()
                duplicate.position(sampleInfo.offset)
                duplicate.limit(sampleInfo.offset + sampleInfo.size)
                duplicate.get(copy)
                pendingBytes += copy.size
                check(pendingBytes <= MAX_PENDING_MUXER_BYTES) {
                    "Audio/video encoders did not become ready in time"
                }
                pending += PendingSample(isAudio, copy, sampleInfo.presentationTimeUs, sampleInfo.flags)
            } else {
                val target = if (isAudio) audioTrackIndex else trackIndex
                val outInfo = MediaCodec.BufferInfo().apply {
                    set(sampleInfo.offset, sampleInfo.size, sampleInfo.presentationTimeUs, sampleInfo.flags)
                }
                val directBuffer = buffer.duplicate()
                directBuffer.position(sampleInfo.offset)
                directBuffer.limit(sampleInfo.offset + sampleInfo.size)
                muxer!!.writeSampleData(target, directBuffer, outInfo)
            }
        }

        try {
            while (!videoEos || !audioEos) {
                var madeProgress = false
                if (!videoEos) {
                    val index = codec.dequeueOutputBuffer(info, 5_000)
                    when {
                        index == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                        index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            check(videoFormat == null) { "Video output format changed more than once" }
                            videoFormat = codec.outputFormat
                            startMuxerIfReady()
                            madeProgress = true
                        }
                        index >= 0 -> {
                            val buffer = codec.getOutputBuffer(index)
                            if (buffer != null && info.size > 0 &&
                                info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                            ) {
                                performance.onEncodedFrame(info.presentationTimeUs)
                                latestEncodedPtsUs = info.presentationTimeUs
                                writeOrQueue(false, buffer, info)
                                if (muxerStarted) rollingWriter?.writeVideo(buffer, info)
                            }
                            videoEos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            codec.releaseOutputBuffer(index, false)
                            madeProgress = true
                        }
                    }
                }

                if (!audioEos) {
                    val audioIndex = audioCodec.dequeueOutputBuffer(audioInfo, if (videoEos) 5_000L else 0L)
                    when {
                        audioIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                        audioIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            check(audioFormat == null) { "Audio output format changed more than once" }
                            audioFormat = audioCodec.outputFormat
                            startMuxerIfReady()
                            madeProgress = true
                        }
                        audioIndex >= 0 -> {
                            val audioBuffer = audioCodec.getOutputBuffer(audioIndex)
                            if (audioBuffer != null && audioInfo.size > 0) {
                                writeOrQueue(true, audioBuffer, audioInfo)
                                if (muxerStarted) rollingWriter?.writeAudio(audioBuffer, audioInfo)
                            }
                            audioEos = audioInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            audioCodec.releaseOutputBuffer(audioIndex, false)
                            madeProgress = true
                        }
                    }
                }

                if (stopping.get() && !madeProgress) {
                    idleAfterStop++
                    check(idleAfterStop <= MAX_IDLE_DRAINS_AFTER_STOP) {
                        "Audio/video encoders did not emit end-of-stream after stop"
                    }
                } else if (madeProgress) {
                    idleAfterStop = 0
                }
            }
            check(muxerStarted) { "Audio/video muxer did not receive both encoder formats" }
            encoderReachedEos = true
        } catch (error: Exception) {
            Log.e(TAG, "Audio/video MP4 encoding failed", error)
            showServiceMessage("A gravação falhou: ${error.message ?: error.javaClass.simpleName}")
        } finally {
            val stats = performance.snapshot()
            Log.i(TAG, "Encoder output: frames=${stats.encodedFrames}, avgFps=${stats.averageFps}, maxGapUs=${stats.maxFrameGapUs}, largeGaps=${stats.gapsOverOneFrame}")
            try { rollingWriter?.finish() } catch (error: Exception) {
                Log.e(TAG, "Could not finalize rolling retro segments", error)
            }
            rollingWriter = null
            finishResources()
        }
    }

    /** Disconnect/reconnect the display surface without destroying the active encoder. */
    @Synchronized
    private fun pauseManualCapture() {
        if (stopping.get()) return
        virtualDisplay?.setSurface(null)
        audioEngine?.setPaused(true)
        manuallyPaused = true
    }

    @Synchronized
    private fun resumeManualCapture() {
        if (stopping.get()) return
        val surface = inputSurface ?: return
        virtualDisplay?.setSurface(surface)
        audioEngine?.setPaused(false)
        manuallyPaused = false
    }

    private fun showFloatingControls() {
        if (overlayView != null) return
        if (!android.provider.Settings.canDrawOverlays(this)) {
            showServiceMessage("A bolinha está sem permissão para sobrepor outros apps.")
            return
        }
        val manager = getSystemService(WINDOW_SERVICE) as WindowManager
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(8, 8, 8, 8)
        }
        val bubbleSize = (64 * resources.displayMetrics.density).toInt()
        val bubble = TextView(this).apply {
            text = "REC"
            textSize = 15f
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFFE53935.toInt())
                setStroke((2 * resources.displayMetrics.density).toInt(), 0xFFFFFFFF.toInt())
            }
            elevation = 8f
            contentDescription = "Controles flutuantes do Cold Clipador"
        }
        val clipBubble = TextView(this).apply {
            text = "CLIP"
            textSize = 13f
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF6A1B9A.toInt())
                setStroke((2 * resources.displayMetrics.density).toInt(), 0xFFFFFFFF.toInt())
            }
            elevation = 8f
            contentDescription = "Salvar os últimos 30 segundos"
        }
        val bubbleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        bubbleRow.addView(bubble, LinearLayout.LayoutParams(bubbleSize, bubbleSize).apply {
            rightMargin = (8 * resources.displayMetrics.density).toInt()
        })
        bubbleRow.addView(clipBubble, LinearLayout.LayoutParams(bubbleSize, bubbleSize))
        panel.addView(bubbleRow)

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(10, 8, 10, 8)
            setBackgroundColor(0xDD202124.toInt())
            visibility = View.GONE
        }
        controls.addView(TextView(this).apply {
            text = "COLD CLIP • GRAVAÇÃO"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 12f
            gravity = Gravity.CENTER
        })
        val pauseResumeButton = Button(this).apply {
            text = if (manuallyPaused) "Continuar" else "Pausar"
            setOnClickListener {
                if (manuallyPaused) {
                    resumeManualCapture()
                    text = "Pausar"
                } else {
                    pauseManualCapture()
                    text = "Continuar"
                }
            }
        }
        controls.addView(pauseResumeButton)
        fun modeText() = if (preferences().getBoolean(KEY_SAVE_FULL_VIDEO, true)) {
            "Modo: gravação manual"
        } else {
            "Modo: só clipes de 30 s"
        }
        controls.addView(Button(this).apply {
            text = modeText()
            setOnClickListener {
                val current = preferences().getBoolean(KEY_SAVE_FULL_VIDEO, true)
                preferences().edit().putBoolean(KEY_SAVE_FULL_VIDEO, !current).apply()
                text = modeText()
            }
        })
        controls.addView(Button(this).apply {
            text = "Parar gravação"
            setOnClickListener { stopCapture() }
        })
        panel.addView(controls)

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else WindowManager.LayoutParams.TYPE_PHONE
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 12
            y = 180
        }

        bubble.setOnClickListener {
            controls.visibility = if (controls.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        clipBubble.setOnClickListener { exportRetroactiveClip(30) }
        fun makeBubbleDraggable(view: View) {
            var downX = 0f
            var downY = 0f
            var startX = 0
            var startY = 0
            var moved = false
            view.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX
                        downY = event.rawY
                        startX = params.x
                        startY = params.y
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - downX
                        val dy = event.rawY - downY
                        if (kotlin.math.abs(dx) > 6f || kotlin.math.abs(dy) > 6f) moved = true
                        if (moved) {
                            params.x = (startX - dx).toInt().coerceAtLeast(0)
                            params.y = (startY + dy).toInt().coerceAtLeast(0)
                            try { manager.updateViewLayout(panel, params) } catch (_: Exception) { }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) view.performClick()
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> true
                    else -> false
                }
            }
        }
        makeBubbleDraggable(bubble)
        makeBubbleDraggable(clipBubble)

        try {
            manager.addView(panel, params)
            overlayManager = manager
            overlayView = panel
        } catch (error: Exception) {
            Log.w(TAG, "Could not display floating controls", error)
            showServiceMessage("Não foi possível mostrar a bolinha: ${error.message ?: error.javaClass.simpleName}")
        }
    }

    private fun exportRetroactiveClip(durationSeconds: Int) {
        val ring = segmentRing
        val writer = rollingWriter
        if (ring == null || writer == null || stopping.get()) {
            showSaveResult(false)
            showServiceMessage("A gravação ainda está iniciando.")
            return
        }
        if (!retroExporting.compareAndSet(false, true)) {
            showServiceMessage("Já existe um clipe sendo salvo.")
            return
        }
        Thread({
            var snapshot: List<SegmentRingBuffer.Segment> = emptyList()
            try {
                // Pede um quadro-chave agora para fechar o trecho atual. Se a tela estiver
                // parada e ele não vier, usa os trechos que já foram fechados.
                try {
                    encoder?.setParameters(android.os.Bundle().apply {
                        putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                    })
                } catch (error: Exception) {
                    Log.w(TAG, "Could not request a sync frame", error)
                }
                writer.checkpointAtNextKeyFrame(3_000L)
                val endMs = ring.latestEndedAtMs()
                    ?: error("Grave pelo menos alguns segundos antes de clipar.")
                snapshot = ring.acquireWindow(endMs, durationSeconds)
                if (snapshot.isEmpty()) error("Ainda não há vídeo para clipar.")
                val output = File(cacheDir, "coldclip_retro_${System.currentTimeMillis()}.mp4")
                RetroClipExporter().export(snapshot, endMs - durationSeconds * 1_000L, endMs, output)
                publishToGallery(output)
                publishedFiles.remove(output.absolutePath)
                output.delete()
                showSaveResult(true)
                showServiceMessage("Clipe salvo na galeria.")
            } catch (error: Exception) {
                Log.e(TAG, "Retroactive clip export failed", error)
                showSaveResult(false)
                showServiceMessage(error.message ?: "Não foi possível salvar o clipe.")
            } finally {
                if (snapshot.isNotEmpty()) {
                    val nowMs = ring.latestEndedAtMs() ?: latestEncodedPtsUs / 1_000L
                    ring.releaseWindow(snapshot, nowMs)
                }
                retroExporting.set(false)
            }
        }, "ColdClip-RetroExport").start()
    }

    private fun preferences() = getSharedPreferences("capture_settings", MODE_PRIVATE)

    /** Selo grande no meio da tela: verde se foi para a galeria, vermelho se não foi. */
    private fun showSaveResult(saved: Boolean) {
        Handler(Looper.getMainLooper()).post {
            if (!android.provider.Settings.canDrawOverlays(this)) return@post
            val manager = getSystemService(WINDOW_SERVICE) as WindowManager
            val size = (80 * resources.displayMetrics.density).toInt()
            val badge = TextView(this).apply {
                text = if (saved) "✓" else "✕"
                textSize = 40f
                setTextColor(0xFFFFFFFF.toInt())
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (saved) 0xFF2E7D32.toInt() else 0xFFC62828.toInt())
                }
            }
            val params = WindowManager.LayoutParams(
                size,
                size,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT
            )
            try {
                manager.addView(badge, params)
                Handler(Looper.getMainLooper()).postDelayed({
                    try { manager.removeView(badge) } catch (_: Exception) { }
                }, 1_800L)
            } catch (error: Exception) {
                Log.w(TAG, "Could not show the save result", error)
            }
        }
    }

    private fun showServiceMessage(message: String) {
        Handler(Looper.getMainLooper()).post {
            android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun removeFloatingControls() {
        val view = overlayView ?: return
        try { overlayManager?.removeView(view) } catch (_: Exception) { }
        overlayView = null
        overlayManager = null
    }
    private fun stopCapture() {
        if (!stopping.compareAndSet(false, true)) return
        virtualDisplay?.release()
        virtualDisplay = null
        if (drainThread != null) {
            Thread({
                try { audioEngine?.signalEndOfInput() } catch (error: Exception) {
                    Log.w(TAG, "Could not signal AAC end of stream", error)
                }
            }, "ColdClip-AudioStop").start()
        } else {
            try { audioEngine?.stop() } catch (_: Exception) { }
            audioEngine = null
        }
        try {
            encoder?.signalEndOfInputStream()
        } catch (error: Exception) {
            Log.w(TAG, "Could not signal encoder end of stream", error)
        }
        if (drainThread == null) finishResources()
    }

    @Synchronized
    private fun finishResources() {
        try { virtualDisplay?.release() } catch (_: Exception) { }
        virtualDisplay = null
        // Stop/release the codec before releasing its input Surface. Releasing the
        // Surface first can race codec teardown on some vendor MediaCodec drivers.
        try { encoder?.stop() } catch (_: Exception) { }
        try { encoder?.release() } catch (_: Exception) { }
        encoder = null
        try { audioEngine?.stop() } catch (_: Exception) { }
        audioEngine = null
        try { inputSurface?.release() } catch (_: Exception) { }
        inputSurface = null
        try {
            if (muxerStarted) {
                muxer?.stop()
                muxerFinalized = true
            }
        } catch (error: Exception) {
            Log.w(TAG, "Could not finalize MP4 muxer", error)
        }
        try { muxer?.release() } catch (_: Exception) { }
        muxer = null
        muxerStarted = false
        try { projection?.stop() } catch (_: Exception) { }
        projection = null
        val file = outputFile
        if (file != null) {
            val keepFull = preferences().getBoolean(KEY_SAVE_FULL_VIDEO, true)
            val complete = file.exists() && file.length() > 0L && muxerFinalized && encoderReachedEos
            var saved = false
            if (keepFull) {
                if (complete) {
                    try {
                        publishToGallery(file)
                        publishedFiles.remove(file.absolutePath)
                        saved = true
                    } catch (error: Exception) {
                        Log.e(TAG, "Could not publish recording to gallery", error)
                    }
                }
                showSaveResult(saved)
                showServiceMessage(if (saved) "Vídeo salvo na galeria." else "O vídeo não foi para a galeria.")
            }
            if (!keepFull || saved || !complete) file.delete()
        }
        outputFile = null
        removeFloatingControls()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun publishToGallery(source: File) {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, source.name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/ColdClipador")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("MediaStore did not create a gallery entry")
        try {
            contentResolver.openOutputStream(uri, "w")?.use { output ->
                source.inputStream().use { input -> input.copyTo(output) }
            } ?: error("Could not open gallery output stream")
            val published = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            check(contentResolver.update(uri, published, null, null) == 1) {
                "Could not finalize gallery entry"
            }
            publishedFiles.add(source.absolutePath)
            try {
                GalleryClipRepository(contentResolver).enforceLimit()
            } catch (error: Exception) {
                // A gallery cleanup failure must never invalidate an already-saved recording.
                Log.w(TAG, "Could not enforce the 100-video gallery limit", error)
            }
        } catch (error: Exception) {
            contentResolver.delete(uri, null, null)
            throw error
        }
    }

    private fun buildNotification(): Notification {
        val channelId = "coldclip_capture"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Gravação de tela",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
                .setContentTitle("Cold Clipador")
                .setContentText("Captura de tela em andamento")
                .setSmallIcon(android.R.drawable.presence_video_online)
                .setOngoing(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("Cold Clipador")
                .setContentText("Captura de tela em andamento")
                .setSmallIcon(android.R.drawable.presence_video_online)
                .setOngoing(true)
                .build()
        }
    }

    override fun onDestroy() {
        stopCapture()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.coldclipador.action.START_CAPTURE"
        const val ACTION_STOP = "com.coldclipador.action.STOP_CAPTURE"
        const val ACTION_PAUSE = "com.coldclipador.action.PAUSE_CAPTURE"
        const val ACTION_RESUME = "com.coldclipador.action.RESUME_CAPTURE"
        const val EXTRA_RESULT_CODE = "projection_result_code"
        const val EXTRA_RESULT_DATA = "projection_result_data"
        const val EXTRA_WIDTH = "capture_width"
        const val EXTRA_HEIGHT = "capture_height"
        const val EXTRA_FPS = "capture_fps"
        const val EXTRA_BITRATE = "capture_bitrate"
        const val EXTRA_CODEC_NAME = "capture_codec_name"
        const val EXTRA_AUDIO_MODE = "capture_audio_mode"
        private const val KEY_SAVE_FULL_VIDEO = "save_full_video"
        private val publishedFiles = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        private const val NOTIFICATION_ID = 4102
        private const val MAX_IDLE_DRAINS_AFTER_STOP = 1_000
        private const val MAX_PENDING_MUXER_BYTES = 8 * 1024 * 1024
        private const val TAG = "ColdClipCapture"
    }
}
