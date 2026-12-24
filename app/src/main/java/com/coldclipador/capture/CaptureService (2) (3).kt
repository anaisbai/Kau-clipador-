package com.coldclipador.capture

import com.coldclipador.SupabaseControl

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
 * One SESSION (projection + virtual display + floating bubble) can hold several RECORDINGS.
 * Clip mode: one recording starts with the session and only feeds the rolling buffer.
 * Manual mode: nothing is recorded until REC is tapped; each stop saves one video and the
 * bubble stays on screen.
 *
 * The activity must obtain screen-capture consent and RECORD_AUDIO permission before starting
 * this service. Playback capture remains subject to Android's per-app capture policy.
 */
class CaptureService : Service() {

    private class VideoSettings(
        val width: Int,
        val height: Int,
        val fps: Int,
        val bitrate: Int,
        val codecName: String,
        val constantBitrate: Boolean
    )

    /** Everything that belongs to ONE recording. */
    private class Recording(
        val id: Int,
        val encoder: MediaCodec,
        val surface: Surface,
        val audio: AudioCaptureEngine,
        val fps: Int,
        /** Full video file and muxer: manual mode only. */
        val file: File?,
        val muxer: MediaMuxer?
    ) {
        val stopping = AtomicBoolean(false)
        val timeline = PauseTimeline()
        @Volatile var paused = false
        /** Manual mode: "Excluir" was tapped, so nothing goes to the gallery. */
        @Volatile var discard = false
        /** Rolling buffer: clip mode only. */
        @Volatile var ring: SegmentRingBuffer? = null
        @Volatile var rolling: RollingMp4SegmentWriter? = null
        @Volatile var latestEncodedPtsUs = 0L
    }

    /** Removes paused time from the timestamps, so a pause does not become a frozen picture. */
    private class PauseTimeline {
        private val pauses = mutableListOf<LongArray>()

        @Synchronized
        fun pause(nowUs: Long) {
            pauses.add(longArrayOf(nowUs, Long.MAX_VALUE))
        }

        @Synchronized
        fun resume(nowUs: Long) {
            val last = pauses.lastOrNull() ?: return
            if (last[1] == Long.MAX_VALUE) last[1] = nowUs
        }

        @Synchronized
        fun map(ptsUs: Long): Long {
            var removed = 0L
            for (pause in pauses) removed += (minOf(ptsUs, pause[1]) - pause[0]).coerceAtLeast(0L)
            return ptsUs - removed
        }
    }

    private class PendingSample(val audio: Boolean, val bytes: ByteArray, val pts: Long, val flags: Int)

    private val mainHandler = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var videoSettings: VideoSettings? = null
    private var audioMode = AudioMode.INTERNAL
    private var manualMode = false
    private var sessionEnding = false
    private var recordingCounter = 0
    @Volatile private var recording: Recording? = null
    private val retroExporting = AtomicBoolean(false)

    private var overlayManager: WindowManager? = null
    private var overlayView: View? = null
    private var bubbleView: TextView? = null
    private var bubbleBackground: GradientDrawable? = null
    private var controlsView: View? = null
    private var pauseButton: Button? = null
    private val restoreBubble = Runnable { renderBubble() }

    /** Rechecks the remote app-control flag without blocking the capture thread. */
    private val remoteStatusPoll = object : Runnable {
        override fun run() {
            if (projection == null || sessionEnding) return
            Thread({
                val status = try {
                    SupabaseControl.fetchStatus()
                } catch (error: Exception) {
                    Log.w(TAG, "Supabase status check failed; closing the session for safety", error)
                    null
                }
                mainHandler.post {
                    if (projection == null || sessionEnding) return@post
                    if (status == null || !SupabaseControl.isAllowed(status)) {
                        showServiceMessage(
                            if (status == null) "Captura encerrada: não foi possível confirmar a autorização."
                            else "Captura encerrada pelo controle remoto."
                        )
                        endSession()
                    } else {
                        mainHandler.postDelayed(this, REMOTE_STATUS_INTERVAL_MS)
                    }
                }
            }, "ColdClip-SupabaseCheck").start()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> endSession()
            ACTION_PAUSE -> {
                pauseManualCapture()
                if (projection == null) stopSelf()
            }
            ACTION_RESUME -> {
                resumeManualCapture()
                if (projection == null) stopSelf()
            }
            ACTION_START -> startSession(intent)
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startSession(intent: Intent) {
        if (projection != null) {
            showServiceMessage("Já está ativo. Toque em Encerrar antes de iniciar de novo.")
            return
        }
        audioMode = try { AudioMode.valueOf(intent.getStringExtra(EXTRA_AUDIO_MODE) ?: AudioMode.INTERNAL.name) }
            catch (_: Exception) { AudioMode.INTERNAL }
        manualMode = intent.getBooleanExtra(EXTRA_MANUAL_MODE, false)
        sessionEnding = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Every audio mode needs RECORD_AUDIO, also playback capture. Since Android 11 a
            // service keeps that access in the background only with the "microphone" type;
            // without it, tapping REC on top of a game cannot open the internal audio.
            val microphoneType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else 0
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
            return
        }
        val width = intent.getIntExtra(EXTRA_WIDTH, 0)
        val height = intent.getIntExtra(EXTRA_HEIGHT, 0)
        val fps = intent.getIntExtra(EXTRA_FPS, 30)
        val bitrate = intent.getIntExtra(EXTRA_BITRATE, 4_000_000)
        val codecName = intent.getStringExtra(EXTRA_CODEC_NAME)
        try {
            require(!codecName.isNullOrBlank()) { "No validated AVC encoder was selected" }
            require(width >= 2 && height >= 2 && width % 2 == 0 && height % 2 == 0)
            require(fps in 30..60 && bitrate in 4_000_000..100_000_000)
            val constantBitrate = intent.getBooleanExtra(EXTRA_CONSTANT_BITRATE, false)
            videoSettings = VideoSettings(width, height, fps, bitrate, codecName, constantBitrate)

            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val activeProjection = manager.getMediaProjection(resultCode, resultData)
                ?: error("MediaProjection authorization was not granted")
            projection = activeProjection
            activeProjection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    if (projection === activeProjection) endSession()
                }
            }, mainHandler)

            // Android 14+ allows only one virtual display per authorization, so it is created
            // once and each recording just plugs its encoder surface into it.
            virtualDisplay = activeProjection.createVirtualDisplay(
                "ColdClipador",
                width,
                height,
                resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                null,
                null,
                null
            ) ?: error("Could not create virtual display")

            isActive = true
            showFloatingControls()
            if (!manualMode) startRecording()
            mainHandler.removeCallbacks(remoteStatusPoll)
            mainHandler.postDelayed(remoteStatusPoll, REMOTE_STATUS_INTERVAL_MS)
        } catch (error: Exception) {
            Log.e(TAG, "Unable to start screen capture", error)
            showServiceMessage("Não foi possível gravar: ${error.message ?: error.javaClass.simpleName}")
            endSession()
        }
    }

    private fun startRecording() {
        if (recording != null || sessionEnding) return
        val activeProjection = projection ?: return
        val display = virtualDisplay ?: return
        val settings = videoSettings ?: return
        val id = ++recordingCounter
        var audio: AudioCaptureEngine? = null
        var codec: MediaCodec? = null
        var surface: Surface? = null
        var file: File? = null
        var muxer: MediaMuxer? = null
        try {
            val engine = AudioCaptureEngine(this, activeProjection, audioMode) { error ->
                Log.e(TAG, "Audio capture input failed", error)
                showServiceMessage("Falha na captura de áudio: ${error.message ?: "erro"}")
                mainHandler.post {
                    if (recording?.id == id) {
                        if (manualMode) stopRecording() else endSession()
                    }
                }
            }
            audio = engine
            engine.start()

            val format = EncoderCapabilityChecker.videoFormat(
                settings.width, settings.height, settings.fps, settings.bitrate, settings.constantBitrate
            )
            val videoCodec = MediaCodec.createByCodecName(settings.codecName)
            codec = videoCodec
            videoCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val input = videoCodec.createInputSurface()
            surface = input

            if (manualMode) {
                val directory = getExternalFilesDir("recordings")
                    ?: error("External recordings directory is unavailable")
                check(directory.exists() || directory.mkdirs())
                val target = File(directory, "coldclip_${System.currentTimeMillis()}.mp4")
                file = target
                muxer = MediaMuxer(target.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }
            videoCodec.start()
            display.setSurface(input)

            val started = Recording(id, videoCodec, input, engine, settings.fps, file, muxer)
            recording = started
            Thread({ drainEncoder(started) }, "ColdClip-MP4-Writer").start()
            renderBubble()
        } catch (error: Exception) {
            recording = null
            try { display.setSurface(null) } catch (_: Exception) { }
            try { codec?.stop() } catch (_: Exception) { }
            try { codec?.release() } catch (_: Exception) { }
            try { audio?.stop() } catch (_: Exception) { }
            try { surface?.release() } catch (_: Exception) { }
            try { muxer?.release() } catch (_: Exception) { }
            file?.delete()
            throw error
        }
    }

    /** Ask the encoders to finish; the writer thread saves the file and reports back. */
    private fun stopRecording() {
        val rec = recording ?: return
        if (!rec.stopping.compareAndSet(false, true)) return
        try { virtualDisplay?.setSurface(null) } catch (_: Exception) { }
        Thread({
            try { rec.audio.signalEndOfInput() } catch (error: Exception) {
                Log.w(TAG, "Could not signal AAC end of stream", error)
            }
        }, "ColdClip-AudioStop").start()
        try {
            rec.encoder.signalEndOfInputStream()
        } catch (error: Exception) {
            Log.w(TAG, "Could not signal encoder end of stream", error)
        }
        renderBubble()
    }

    /** Manual mode: stop the current recording and throw it away. The bubble stays. */
    private fun discardRecording() {
        val rec = recording ?: return
        if (!manualMode || rec.stopping.get()) return
        rec.discard = true
        stopRecording()
    }

    private fun drainEncoder(rec: Recording) {
        val info = MediaCodec.BufferInfo()
        val audioInfo = MediaCodec.BufferInfo()
        var videoFormat: MediaFormat? = null
        var audioFormat: MediaFormat? = null
        var videoEos = false
        var audioEos = false
        var reachedEos = false
        var ready = false
        var idleAfterStop = 0
        var videoTrack = -1
        var audioTrack = -1
        var lastVideoPtsUs = -1L
        var lastAudioPtsUs = -1L
        val pending = mutableListOf<PendingSample>()
        var pendingBytes = 0
        val performance = CapturePerformanceMonitor(rec.fps)

        fun write(isAudio: Boolean, data: ByteBuffer, sample: MediaCodec.BufferInfo) {
            val full = rec.muxer
            if (full != null) {
                val last = if (isAudio) lastAudioPtsUs else lastVideoPtsUs
                // Audio is already gapless (its clock stops while paused); only video is shifted.
                val time = if (isAudio) sample.presentationTimeUs
                    else rec.timeline.map(sample.presentationTimeUs)
                val pts = maxOf(time, last + 1L)
                if (isAudio) lastAudioPtsUs = pts else lastVideoPtsUs = pts
                val outInfo = MediaCodec.BufferInfo().apply {
                    set(sample.offset, sample.size, pts, sample.flags)
                }
                val view = data.duplicate()
                view.position(sample.offset)
                view.limit(sample.offset + sample.size)
                full.writeSampleData(if (isAudio) audioTrack else videoTrack, view, outInfo)
            } else {
                if (isAudio) rec.rolling?.writeAudio(data, sample)
                else rec.rolling?.writeVideo(data, sample)
            }
        }

        fun startOutputIfReady() {
            val video = videoFormat ?: return
            val audio = audioFormat ?: return
            if (ready) return
            val full = rec.muxer
            if (full != null) {
                videoTrack = full.addTrack(video)
                audioTrack = full.addTrack(audio)
                full.start()
            } else {
                val segmentDirectory = getExternalFilesDir("retro_segments")
                    ?: File(filesDir, "retro_segments")
                segmentDirectory.listFiles()?.forEach { stale ->
                    if (stale.isFile && stale.name.startsWith("retro_")) stale.delete()
                }
                val ring = SegmentRingBuffer(segmentDirectory, retentionSeconds = 60, maxSegments = 512)
                rec.ring = ring
                rec.rolling = RollingMp4SegmentWriter(segmentDirectory, segmentDurationUs = 5_000_000L) { segment ->
                    ring.addSegment(segment)
                    Log.d(TAG, "Retro buffer segment finalized: ${segment.file.name}")
                }.also { it.start(video, audio) }
            }
            ready = true
            pending.sortedBy { it.pts }.forEach { sample ->
                val sampleInfo = MediaCodec.BufferInfo().apply {
                    set(0, sample.bytes.size, sample.pts, sample.flags)
                }
                val sampleBuffer = ByteBuffer.allocateDirect(sample.bytes.size).apply {
                    put(sample.bytes)
                    flip()
                }
                write(sample.audio, sampleBuffer, sampleInfo)
            }
            pending.clear()
            pendingBytes = 0
        }

        fun writeOrQueue(isAudio: Boolean, buffer: ByteBuffer, sampleInfo: MediaCodec.BufferInfo) {
            if (sampleInfo.size <= 0 || sampleInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) return
            if (ready) {
                write(isAudio, buffer, sampleInfo)
                return
            }
            val copy = ByteArray(sampleInfo.size)
            val duplicate = buffer.duplicate()
            duplicate.position(sampleInfo.offset)
            duplicate.limit(sampleInfo.offset + sampleInfo.size)
            duplicate.get(copy)
            pendingBytes += copy.size
            check(pendingBytes <= MAX_PENDING_MUXER_BYTES) {
                "Audio/video encoders did not become ready in time"
            }
            pending.add(PendingSample(isAudio, copy, sampleInfo.presentationTimeUs, sampleInfo.flags))
        }

        try {
            val videoCodec = rec.encoder
            val audioCodec = rec.audio.encoder
            while (!videoEos || !audioEos) {
                var madeProgress = false
                if (!videoEos) {
                    val index = videoCodec.dequeueOutputBuffer(info, 5_000)
                    when {
                        index == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                        index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            check(videoFormat == null) { "Video output format changed more than once" }
                            videoFormat = videoCodec.outputFormat
                            startOutputIfReady()
                            madeProgress = true
                        }
                        index >= 0 -> {
                            val buffer = videoCodec.getOutputBuffer(index)
                            if (buffer != null && info.size > 0 &&
                                info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                            ) {
                                performance.onEncodedFrame(info.presentationTimeUs)
                                rec.latestEncodedPtsUs = info.presentationTimeUs
                                writeOrQueue(false, buffer, info)
                            }
                            videoEos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            videoCodec.releaseOutputBuffer(index, false)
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
                            startOutputIfReady()
                            madeProgress = true
                        }
                        audioIndex >= 0 -> {
                            val audioBuffer = audioCodec.getOutputBuffer(audioIndex)
                            if (audioBuffer != null && audioInfo.size > 0) {
                                writeOrQueue(true, audioBuffer, audioInfo)
                            }
                            audioEos = audioInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            audioCodec.releaseOutputBuffer(audioIndex, false)
                            madeProgress = true
                        }
                    }
                }

                if (rec.stopping.get() && !madeProgress) {
                    idleAfterStop++
                    check(idleAfterStop <= MAX_IDLE_DRAINS_AFTER_STOP) {
                        "Audio/video encoders did not emit end-of-stream after stop"
                    }
                } else if (madeProgress) {
                    idleAfterStop = 0
                }
            }
            check(ready) { "Audio/video muxer did not receive both encoder formats" }
            reachedEos = true
        } catch (error: Exception) {
            Log.e(TAG, "Audio/video MP4 encoding failed", error)
            if (!rec.discard) {
                showServiceMessage("A gravação falhou: ${error.message ?: error.javaClass.simpleName}")
            }
        } finally {
            val stats = performance.snapshot()
            Log.i(TAG, "Encoder output: frames=${stats.encodedFrames}, avgFps=${stats.averageFps}, maxGapUs=${stats.maxFrameGapUs}, largeGaps=${stats.gapsOverOneFrame}")
            // If the writer failed by itself, unplug the display before releasing the surface.
            if (!rec.stopping.getAndSet(true)) {
                try { virtualDisplay?.setSurface(null) } catch (_: Exception) { }
            }
            try { rec.rolling?.finish() } catch (error: Exception) {
                Log.e(TAG, "Could not finalize rolling retro segments", error)
            }
            rec.rolling = null
            val saved = releaseAndPublish(rec, ready, reachedEos)
            mainHandler.post { onRecordingFinished(rec, saved) }
        }
    }

    /** Runs on the writer thread. Returns true when a full video reached the gallery. */
    private fun releaseAndPublish(rec: Recording, muxerStarted: Boolean, reachedEos: Boolean): Boolean {
        // Stop/release the codec before releasing its input Surface. Releasing the
        // Surface first can race codec teardown on some vendor MediaCodec drivers.
        try { rec.encoder.stop() } catch (_: Exception) { }
        try { rec.encoder.release() } catch (_: Exception) { }
        try { rec.audio.stop() } catch (_: Exception) { }
        try { rec.surface.release() } catch (_: Exception) { }

        val muxer = rec.muxer ?: return false
        val file = rec.file ?: return false
        var finalized = false
        try {
            if (muxerStarted) {
                muxer.stop()
                finalized = true
            }
        } catch (error: Exception) {
            Log.w(TAG, "Could not finalize MP4 muxer", error)
        }
        try { muxer.release() } catch (_: Exception) { }

        val complete = file.exists() && file.length() > 0L && finalized && reachedEos
        var saved = false
        if (complete && !rec.discard) {
            try {
                publishToGallery(file)
                saved = true
            } catch (error: Exception) {
                Log.e(TAG, "Could not publish recording to gallery", error)
            }
        }
        if (saved || !complete || rec.discard) file.delete()
        return saved
    }

    private fun onRecordingFinished(rec: Recording, saved: Boolean) {
        if (recording !== rec) return
        recording = null
        if (manualMode && rec.discard) {
            renderBubble()
            showServiceMessage("Gravação excluída.")
        } else if (manualMode) {
            showSaveResult(saved)
            showServiceMessage(if (saved) "Vídeo salvo na galeria." else "O vídeo não foi para a galeria.")
        }
        // In clip mode the session cannot go on without its buffer.
        if (sessionEnding || !manualMode) closeSession()
    }

    private fun endSession() {
        if (sessionEnding) return
        sessionEnding = true
        if (recording != null) stopRecording() else closeSession()
    }

    private fun closeSession() {
        mainHandler.removeCallbacks(remoteStatusPoll)
        sessionEnding = true
        try { virtualDisplay?.release() } catch (_: Exception) { }
        virtualDisplay = null
        val activeProjection = projection
        projection = null
        try { activeProjection?.stop() } catch (_: Exception) { }
        removeFloatingControls()
        isActive = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** Disconnect the display surface without destroying the active encoder. */
    private fun pauseManualCapture() {
        val rec = recording ?: return
        if (!manualMode || rec.paused || rec.stopping.get()) return
        rec.paused = true
        rec.timeline.pause(System.nanoTime() / 1_000L)
        virtualDisplay?.setSurface(null)
        rec.audio.setPaused(true)
        renderBubble()
    }

    private fun resumeManualCapture() {
        val rec = recording ?: return
        if (!manualMode || !rec.paused || rec.stopping.get()) return
        rec.paused = false
        rec.timeline.resume(System.nanoTime() / 1_000L)
        virtualDisplay?.setSurface(rec.surface)
        rec.audio.setPaused(false)
        renderBubble()
    }

    private fun showFloatingControls() {
        if (overlayView != null) return
        if (!android.provider.Settings.canDrawOverlays(this)) {
            showServiceMessage("A bolinha está sem permissão para sobrepor outros apps.")
            return
        }
        val manager = getSystemService(WINDOW_SERVICE) as WindowManager
        val density = resources.displayMetrics.density
        // Aligned to the right so the bubble does not move when the manual controls open.
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            setPadding(8, 8, 8, 8)
        }
        val bubbleSize = (64 * density).toInt()
        val background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setStroke((2 * density).toInt(), 0xFFFFFFFF.toInt())
        }
        val bubble = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
            this.background = background
            elevation = 8f
        }
        panel.addView(bubble, LinearLayout.LayoutParams(bubbleSize, bubbleSize))

        var controls: LinearLayout? = null
        if (manualMode) {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(10, 8, 10, 8)
                setBackgroundColor(0xDD202124.toInt())
                // Keep manual controls visible directly under the REC bubble.
                visibility = View.VISIBLE
            }
            val pause = Button(this).apply {
                text = "Pausar"
                setOnClickListener {
                    if (recording?.paused == true) resumeManualCapture() else pauseManualCapture()
                }
            }
            fun controlButtonParams() = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            box.addView(pause, controlButtonParams())
            box.addView(Button(this).apply {
                text = "Parar"
                contentDescription = "Parar e finalizar a gravação manual"
                isEnabled = true
                visibility = View.VISIBLE
                setOnClickListener {
                    box.visibility = View.GONE
                    stopRecording()
                }
            }, controlButtonParams())
            box.addView(Button(this).apply {
                text = "Excluir gravação"
                contentDescription = "Excluir gravação manual sem salvar na galeria"
                isEnabled = true
                visibility = View.VISIBLE
                setOnClickListener {
                    box.visibility = View.GONE
                    discardRecording()
                }
            }, controlButtonParams())
            panel.addView(box)
            pauseButton = pause
            controls = box
        }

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

        bubble.setOnClickListener { onBubbleTapped() }

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        bubble.setOnTouchListener { view, event ->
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

        try {
            manager.addView(panel, params)
            overlayManager = manager
            overlayView = panel
            bubbleView = bubble
            bubbleBackground = background
            controlsView = controls
            renderBubble()
        } catch (error: Exception) {
            Log.w(TAG, "Could not display floating controls", error)
            showServiceMessage("Não foi possível mostrar a bolinha: ${error.message ?: error.javaClass.simpleName}")
        }
    }

    private fun onBubbleTapped() {
        if (!manualMode) {
            exportRetroactiveClip(30)
            return
        }
        val rec = recording
        if (rec == null) {
            try {
                startRecording()
                if (recording != null) controlsView?.visibility = View.VISIBLE
            } catch (error: Exception) {
                Log.e(TAG, "Unable to start recording", error)
                showServiceMessage("Não foi possível gravar: ${error.message ?: error.javaClass.simpleName}")
                showSaveResult(false)
            }
        } else if (rec.stopping.get()) {
            showServiceMessage("Ainda salvando o vídeo anterior.")
        } else {
            val controls = controlsView ?: return
            controls.visibility = if (controls.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
    }

    /** Draws the bubble according to the current state. */
    private fun renderBubble() {
        val bubble = bubbleView ?: return
        bubble.removeCallbacks(restoreBubble)
        val rec = recording
        bubble.textSize = 14f
        if (manualMode) {
            bubble.text = when {
                rec == null -> "REC"
                rec.stopping.get() -> "..."
                rec.paused -> "PAUSA"
                else -> "● REC"
            }
            bubble.contentDescription = "Gravação manual"
            bubbleBackground?.setColor(COLOR_RED)
        } else {
            bubble.text = "CLIP"
            bubble.contentDescription = "Salvar os últimos 30 segundos"
            bubbleBackground?.setColor(COLOR_PURPLE)
        }
        pauseButton?.text = if (rec?.paused == true) "Continuar" else "Pausar"
        // Do not hide the manual controls when idle: "Excluir gravação" stays visible
        // in the floating REC control panel, ready for the next manual recording.
    }

    private fun exportRetroactiveClip(durationSeconds: Int) {
        val rec = recording
        val ring = rec?.ring
        val writer = rec?.rolling
        if (rec == null || ring == null || writer == null || rec.stopping.get()) {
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
                    rec.encoder.setParameters(android.os.Bundle().apply {
                        putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                    })
                } catch (error: Exception) {
                    Log.w(TAG, "Could not request a sync frame", error)
                }
                writer.checkpointAtNextKeyFrame(3_000L)
                val endMs = ring.latestEndedAtMs()
                    ?: error("Grave pelo menos alguns segundos antes de clipar.")
                // Never refuse a clip: save the last 30 s, or everything there is so far.
                snapshot = ring.acquireWindow(endMs, durationSeconds)
                if (snapshot.isEmpty()) error("Ainda não há vídeo para clipar.")
                val coveredSeconds = ((endMs - snapshot.minOf { it.startedAtMs }) / 1_000L)
                    .coerceAtMost(durationSeconds.toLong())
                val output = File(cacheDir, "coldclip_retro_${System.currentTimeMillis()}.mp4")
                RetroClipExporter().export(snapshot, endMs - durationSeconds * 1_000L, endMs, output)
                publishToGallery(output)
                output.delete()
                // Confirma na bolinha somente depois que o vídeo foi publicado na galeria.
                showSaveResult(true)
                // Não mostrar Toast de sucesso para clipes de 30 segundos.
            } catch (error: Exception) {
                Log.e(TAG, "Retroactive clip export failed", error)
                showSaveResult(false)
                showServiceMessage(error.message ?: "Não foi possível salvar o clipe.")
            } finally {
                if (snapshot.isNotEmpty()) {
                    val nowMs = ring.latestEndedAtMs() ?: rec.latestEncodedPtsUs / 1_000L
                    ring.releaseWindow(snapshot, nowMs)
                }
                retroExporting.set(false)
            }
        }, "ColdClip-RetroExport").start()
    }

    /** O confere aparece na própria bolinha: mesmo lugar e mesmo tamanho. */
    private fun showSaveResult(saved: Boolean) {
        mainHandler.post {
            val bubble = bubbleView ?: return@post
            bubble.removeCallbacks(restoreBubble)
            bubble.text = if (saved) "✓" else "✕"
            bubble.textSize = 30f
            bubbleBackground?.setColor(if (saved) COLOR_GREEN else COLOR_GRAY)
            bubble.postDelayed(restoreBubble, 1_500L)
        }
    }

    private fun showServiceMessage(message: String) {
        mainHandler.post {
            android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun removeFloatingControls() {
        val view = overlayView ?: return
        bubbleView?.removeCallbacks(restoreBubble)
        try { overlayManager?.removeView(view) } catch (_: Exception) { }
        overlayView = null
        overlayManager = null
        bubbleView = null
        bubbleBackground = null
        controlsView = null
        pauseButton = null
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
        endSession()
        isActive = false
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
        const val EXTRA_CONSTANT_BITRATE = "capture_constant_bitrate"
        const val EXTRA_CODEC_NAME = "capture_codec_name"
        const val EXTRA_AUDIO_MODE = "capture_audio_mode"
        const val EXTRA_MANUAL_MODE = "capture_manual_mode"

        /** True while the floating bubble is on screen (read by the main screen). */
        @Volatile
        var isActive = false
            private set

        private const val COLOR_RED = 0xFFE53935.toInt()
        private const val COLOR_PURPLE = 0xFF6A1B9A.toInt()
        private const val COLOR_GRAY = 0xFF424242.toInt()
        private const val COLOR_GREEN = 0xFF2E7D32.toInt()
        private const val NOTIFICATION_ID = 4102
        private const val MAX_IDLE_DRAINS_AFTER_STOP = 1_000
        private const val MAX_PENDING_MUXER_BYTES = 48 * 1024 * 1024
        private const val TAG = "ColdClipCapture"
        private const val REMOTE_STATUS_INTERVAL_MS = 5_000L
    }
}