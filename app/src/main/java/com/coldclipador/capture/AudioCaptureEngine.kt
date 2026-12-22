package com.coldclipador.capture

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Process
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures Android playback and/or microphone PCM16 mono, mixes concurrent
 * source blocks, and encodes AAC-LC. The owner drains encoder output.
 */
class AudioCaptureEngine(
    private val context: Context,
    private val projection: MediaProjection,
    private val mode: AudioMode,
    private val sampleRate: Int = 44_100,
    private val onFailure: (Throwable) -> Unit = {}
) {
    private val running = AtomicBoolean(false)
    @Volatile private var paused = false
    private val playbackQueue = ArrayBlockingQueue<ShortArray>(12)
    private val microphoneQueue = ArrayBlockingQueue<ShortArray>(12)
    private val readerThreads = mutableListOf<Thread>()
    private var playbackRecord: AudioRecord? = null
    private var microphoneRecord: AudioRecord? = null
    private var codec: MediaCodec? = null
    private var inputThread: Thread? = null

    val encoder: MediaCodec
        get() = codec ?: error("AAC encoder is not initialized")

    fun start(): MediaCodec {
        check(running.compareAndSet(false, true)) { "Audio capture already started" }
        try {
            check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                "A permissão de microfone/áudio precisa ser concedida antes de iniciar."
            }
            val channelMask = AudioFormat.CHANNEL_IN_MONO
            val minBytes = AudioRecord.getMinBufferSize(
                sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT
            )
            check(minBytes > 0) { "Formato de áudio não suportado pelo aparelho" }
            val recordBufferBytes = maxOf(minBytes * 2, 8_192)

            if (mode == AudioMode.INTERNAL || mode == AudioMode.INTERNAL_AND_MICROPHONE) {
                val playbackConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()
                playbackRecord = AudioRecord.Builder()
                    .setAudioPlaybackCaptureConfig(playbackConfig)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(channelMask)
                            .build()
                    )
                    .setBufferSizeInBytes(recordBufferBytes)
                    .build()
                check(playbackRecord?.state == AudioRecord.STATE_INITIALIZED) {
                    "Não foi possível inicializar a captura de áudio interno"
                }
            }

            if (mode == AudioMode.MICROPHONE || mode == AudioMode.INTERNAL_AND_MICROPHONE) {
                microphoneRecord = AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(channelMask)
                            .build()
                    )
                    .setBufferSizeInBytes(recordBufferBytes)
                    .build()
                check(microphoneRecord?.state == AudioRecord.STATE_INITIALIZED) {
                    "Não foi possível inicializar o microfone"
                }
            }

            val audioFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, recordBufferBytes)
            }
            val aac = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec = aac
            aac.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            aac.start()

            playbackRecord?.startRecording()
            microphoneRecord?.startRecording()
            playbackRecord?.let { startReader(it, playbackQueue, "Playback") }
            microphoneRecord?.let { startReader(it, microphoneQueue, "Microphone") }
            inputThread = Thread({ feedPcm() }, "ColdClip-AudioMixer").apply {
                priority = Process.THREAD_PRIORITY_AUDIO
                start()
            }
            return aac
        } catch (error: Throwable) {
            stop()
            throw error
        }
    }

    private fun startReader(record: AudioRecord, queue: ArrayBlockingQueue<ShortArray>, label: String) {
        val thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            try {
                while (running.get()) {
                    val block = ShortArray(FRAME_SAMPLES)
                    var filled = 0
                    while (running.get() && filled < FRAME_SAMPLES) {
                        val count = record.read(block, filled, FRAME_SAMPLES - filled)
                        if (count < 0) throw IllegalStateException("$label audio read failed: $count")
                        filled += count
                    }
                    if (filled == FRAME_SAMPLES && running.get() && !queue.offer(block)) {
                        queue.poll()
                        queue.offer(block)
                    }
                }
            } catch (error: Throwable) {
                if (running.get()) onFailure(error)
            }
        }, "ColdClip-$label-Reader")
        readerThreads += thread
        thread.start()
    }

    private fun feedPcm() {
        var ptsUs = System.nanoTime() / 1_000L
        try {
            while (running.get()) {
                if (paused) {
                    playbackQueue.clear()
                    microphoneQueue.clear()
                    ptsUs = System.nanoTime() / 1_000L
                    Thread.sleep(10)
                    continue
                }
                val playback = if (playbackRecord != null) playbackQueue.poll(100, TimeUnit.MILLISECONDS) else null
                val microphone = if (microphoneRecord != null) microphoneQueue.poll(100, TimeUnit.MILLISECONDS) else null
                if ((playbackRecord != null && playback == null) ||
                    (microphoneRecord != null && microphone == null)
                ) continue

                val inputIndex = encoder.dequeueInputBuffer(10_000)
                if (inputIndex < 0) continue
                val input = encoder.getInputBuffer(inputIndex) ?: continue
                input.clear()
                val bytesNeeded = FRAME_SAMPLES * 2
                if (input.remaining() < bytesNeeded) {
                    encoder.queueInputBuffer(inputIndex, 0, 0, ptsUs, 0)
                    continue
                }
                for (i in 0 until FRAME_SAMPLES) {
                    val mixed = when {
                        playback != null && microphone != null ->
                            playback[i].toInt() / 2 + microphone[i].toInt() / 2
                        playback != null -> playback[i].toInt()
                        microphone != null -> microphone[i].toInt()
                        else -> 0
                    }
                    input.putShort(mixed.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
                }
                encoder.queueInputBuffer(inputIndex, 0, bytesNeeded, ptsUs, 0)
                ptsUs += FRAME_SAMPLES * 1_000_000L / sampleRate
            }
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (error: Throwable) {
            if (running.get()) onFailure(error)
        }
    }

    fun setPaused(value: Boolean) {
        paused = value
        if (!value) {
            playbackQueue.clear()
            microphoneQueue.clear()
        }
    }

    fun signalEndOfInput() {
        running.set(false)
        stopReaders()
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            var inputIndex = -1
            while (inputIndex < 0 && System.nanoTime() < deadline) {
                inputIndex = encoder.dequeueInputBuffer(10_000)
            }
            if (inputIndex >= 0) encoder.queueInputBuffer(
                inputIndex, 0, 0, System.nanoTime() / 1_000L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
            ) else {
                onFailure(IllegalStateException("AAC encoder did not accept end-of-stream"))
            }
        } catch (error: Exception) {
            onFailure(error)
        }
    }

    private fun stopReaders() {
        try { playbackRecord?.stop() } catch (_: Exception) { }
        try { microphoneRecord?.stop() } catch (_: Exception) { }
        readerThreads.forEach { it.interrupt() }
        try { inputThread?.interrupt() } catch (_: Exception) { }
        readerThreads.forEach {
            try { it.join(500) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
        try { inputThread?.join(500) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        readerThreads.clear()
        inputThread = null
    }

    fun stop() {
        running.set(false)
        stopReaders()
        try { playbackRecord?.release() } catch (_: Exception) { }
        try { microphoneRecord?.release() } catch (_: Exception) { }
        playbackRecord = null
        microphoneRecord = null
        try { codec?.stop() } catch (_: Exception) { }
        try { codec?.release() } catch (_: Exception) { }
        codec = null
        playbackQueue.clear()
        microphoneQueue.clear()
    }

    private companion object {
        const val FRAME_SAMPLES = 441 // 10 ms at 44.1 kHz
    }
}
