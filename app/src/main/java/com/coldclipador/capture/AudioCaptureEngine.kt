package com.coldclipador.capture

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
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures selected Android playback and/or microphone audio, mixes PCM16 mono,
 * and encodes AAC-LC. The owner drains codec output and muxes it with video.
 */
class AudioCaptureEngine(
    private val projection: MediaProjection,
    private val mode: AudioMode,
    private val sampleRate: Int = 44_100,
    private val onFailure: (Throwable) -> Unit = {}
) {
    private val running = AtomicBoolean(false)
    private var playbackRecord: AudioRecord? = null
    private var microphoneRecord: AudioRecord? = null
    private var codec: MediaCodec? = null
    private var inputThread: Thread? = null

    val encoder: MediaCodec
        get() = codec ?: error("AAC encoder is not initialized")

    fun start(): MediaCodec {
        check(running.compareAndSet(false, true)) { "Audio capture already started" }
        try {
            val channelMask = AudioFormat.CHANNEL_IN_MONO
            val minBytes = AudioRecord.getMinBufferSize(
                sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT
            )
            check(minBytes > 0) { "Formato de áudio não suportado pelo aparelho" }
            val readBytes = maxOf(minBytes * 2, 8_192)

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
                    .setBufferSizeInBytes(readBytes)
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
                    .setBufferSizeInBytes(readBytes)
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
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, readBytes)
            }
            val aac = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec = aac
            aac.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            aac.start()

            playbackRecord?.startRecording()
            microphoneRecord?.startRecording()
            inputThread = Thread({ feedPcm(readBytes) }, "ColdClip-AudioInput").apply {
                priority = Process.THREAD_PRIORITY_AUDIO
                start()
            }
            return aac
        } catch (error: Throwable) {
            stop()
            throw error
        }
    }

    private fun feedPcm(bufferBytes: Int) {
        val playback = playbackRecord
        val microphone = microphoneRecord
        val playbackPcm = ShortArray(bufferBytes / 2)
        val microphonePcm = ShortArray(bufferBytes / 2)
        val mixedPcm = ShortArray(bufferBytes / 2)
        var ptsUs = System.nanoTime() / 1_000L
        try {
            while (running.get()) {
                val playbackCount = playback?.read(playbackPcm, 0, playbackPcm.size)
                    ?: playbackPcm.size.also { playbackPcm.fill(0) }
                val microphoneCount = microphone?.read(microphonePcm, 0, microphonePcm.size)
                    ?: microphonePcm.size.also { microphonePcm.fill(0) }
                if (playbackCount < 0 || microphoneCount < 0) {
                    throw IllegalStateException("Falha durante a leitura do áudio")
                }
                val samples = minOf(
                    if (playback == null) Int.MAX_VALUE else playbackCount,
                    if (microphone == null) Int.MAX_VALUE else microphoneCount
                )
                if (samples <= 0) continue
                for (i in 0 until samples) {
                    val internal = if (playback == null) 0 else playbackPcm[i].toInt()
                    val mic = if (microphone == null) 0 else microphonePcm[i].toInt()
                    mixedPcm[i] = ((internal + mic).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())).toShort()
                }
                val inputIndex = encoder.dequeueInputBuffer(10_000)
                if (inputIndex < 0) continue
                val input = encoder.getInputBuffer(inputIndex) ?: continue
                input.clear()
                val byteCount = samples * 2
                if (input.remaining() < byteCount) {
                    encoder.queueInputBuffer(inputIndex, 0, 0, ptsUs, 0)
                    continue
                }
                for (i in 0 until samples) input.putShort(mixedPcm[i])
                encoder.queueInputBuffer(inputIndex, 0, byteCount, ptsUs, 0)
                ptsUs += samples * 1_000_000L / sampleRate
            }
        } catch (error: Throwable) {
            if (running.get()) onFailure(error)
        }
    }

    fun signalEndOfInput() {
        running.set(false)
        try { playbackRecord?.stop() } catch (_: Exception) { }
        try { microphoneRecord?.stop() } catch (_: Exception) { }
        try { inputThread?.join(750) } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        try {
            val index = encoder.dequeueInputBuffer(10_000)
            if (index >= 0) encoder.queueInputBuffer(
                index, 0, 0, System.nanoTime() / 1_000L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
            )
        } catch (_: Exception) { }
    }

    fun stop() {
        running.set(false)
        try { playbackRecord?.stop() } catch (_: Exception) { }
        try { microphoneRecord?.stop() } catch (_: Exception) { }
        try { inputThread?.join(500) } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        inputThread = null
        try { playbackRecord?.release() } catch (_: Exception) { }
        try { microphoneRecord?.release() } catch (_: Exception) { }
        playbackRecord = null
        microphoneRecord = null
        try { codec?.stop() } catch (_: Exception) { }
        try { codec?.release() } catch (_: Exception) { }
        codec = null
    }
}
