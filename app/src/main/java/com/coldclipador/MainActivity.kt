package com.coldclipador

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.Manifest
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.Gravity
import android.net.Uri
import android.provider.Settings
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.coldclipador.capture.CaptureService
import com.coldclipador.capture.EncoderCapabilityChecker
import com.coldclipador.capture.GalleryClipRepository
import com.coldclipador.capture.AudioMode

class MainActivity : Activity() {
    private val preferences by lazy { getSharedPreferences("capture_settings", MODE_PRIVATE) }
    private var statusLabel: TextView? = null
    private var pendingCaptureAfterAudioPermission = false
    private var pendingCaptureAfterOverlayPermission = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(24, 24, 24, 24)
        }

        fun label(value: String, size: Float = 18f): TextView {
            return TextView(this).apply {
                text = value
                textSize = size
                setPadding(0, 10, 0, 6)
                root.addView(this)
            }
        }

        fun setting(title: String, key: String, values: List<String>, defaultValue: String) {
            label(title)
            val spinner = Spinner(this)
            spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, values)
            val saved = preferences.getString(key, defaultValue) ?: defaultValue
            spinner.setSelection(values.indexOf(saved).let { if (it >= 0) it else 0 }, false)
            spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    preferences.edit().putString(key, values[position]).apply()
                }
            }
            root.addView(spinner)
        }

        label("COLD CLIPADOR", 26f)
        label("Gravação de tela, áudio e clipes retroativos", 15f)
        setting("Resolução", "resolution", listOf("480p", "720p", "1080p", "2K"), "480p")
        setting("FPS", "fps", listOf("30", "60"), "30")
        label("Bitrate")
        val legacyBitrate = (preferences.getString("bitrate", "4 Mbps") ?: "4 Mbps")
            .substringBefore(" ").toIntOrNull() ?: 4
        val initialBitrate = preferences.getInt("bitrate_mbps", legacyBitrate).coerceIn(4, 100)
        val bitrateValue = label("$initialBitrate Mbps", 15f)
        val bitrateSlider = SeekBar(this).apply {
            max = 96
            progress = initialBitrate - 4
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val value = progress + 4
                    bitrateValue.text = "$value Mbps"
                    preferences.edit().putInt("bitrate_mbps", value).apply()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
        root.addView(bitrateSlider)
        setting("Áudio", "audio_mode", listOf("Interno", "Microfone", "Interno + microfone"), "Interno")

        val overlayPermission = Button(this).apply {
            text = "Ativar permissão da bolinha flutuante"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    val permissionIntent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                    startActivity(permissionIntent)
                } else {
                    Toast.makeText(this@MainActivity, "Permissão da bolinha já está ativa.", Toast.LENGTH_SHORT).show()
                }
            }
        }
        root.addView(overlayPermission)

        val gallery = Button(this).apply {
            text = "Gerenciar vídeos salvos (máx. 100)"
            setOnClickListener { showSavedClips() }
        }
        root.addView(gallery)

        val start = Button(this).apply {
            text = "Iniciar gravação de tela"
            setOnClickListener { beginCaptureFlow() }
        }
        root.addView(start)

        val pause = Button(this).apply {
            text = "Pausar gravação"
            setOnClickListener {
                startService(Intent(this@MainActivity, CaptureService::class.java).setAction(CaptureService.ACTION_PAUSE))
                statusLabel?.text = "Pausa solicitada."
            }
        }
        root.addView(pause)

        val resume = Button(this).apply {
            text = "Retomar gravação"
            setOnClickListener {
                startService(Intent(this@MainActivity, CaptureService::class.java).setAction(CaptureService.ACTION_RESUME))
                statusLabel?.text = "Retomada solicitada."
            }
        }
        root.addView(resume)

        val stop = Button(this).apply {
            text = "Parar gravação"
            setOnClickListener {
                startService(Intent(this@MainActivity, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
                statusLabel?.text = "Solicitação para parar enviada."
            }
        }
        root.addView(stop)
        statusLabel = label("Pronto. Configure o áudio e inicie a captura.", 14f)
        label("Escolha áudio interno, microfone ou os dois. A captura interna depende das regras do Android e do aplicativo/jogo; alguns sons podem ser bloqueados.", 13f)
        setContentView(root)
    }

    private fun beginCaptureFlow() {
        // The capture service intentionally refuses to show floating controls without
        // overlay permission. Request it before MediaProjection so the user never
        // starts a session that silently has no REC/CLIP bubbles.
        if (!Settings.canDrawOverlays(this)) {
            pendingCaptureAfterOverlayPermission = true
            val permissionIntent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(permissionIntent)
            Toast.makeText(
                this,
                "Ative a permissão para mostrar as bolhas REC e CLIP. Depois volte ao Cold Clipador.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingCaptureAfterAudioPermission = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_AUDIO_PERMISSION)
        } else {
            requestScreenCaptureConsent()
        }
    }

    override fun onResume() {
        super.onResume()
        if (pendingCaptureAfterOverlayPermission && Settings.canDrawOverlays(this)) {
            pendingCaptureAfterOverlayPermission = false
            beginCaptureFlow()
        }
    }

    private fun requestScreenCaptureConsent() {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CAPTURE)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_AUDIO_PERMISSION) return
        val wasPending = pendingCaptureAfterAudioPermission
        pendingCaptureAfterAudioPermission = false
        if (wasPending && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            requestScreenCaptureConsent()
        } else if (wasPending) {
            statusLabel?.text = "Permissão de áudio necessária para iniciar a captura."
        }
    }

    private fun showSavedClips() {
        val repository = GalleryClipRepository(contentResolver)
        val clips = try {
            repository.listNewestFirst()
        } catch (error: Exception) {
            Toast.makeText(this, "Não foi possível listar os vídeos.", Toast.LENGTH_LONG).show()
            return
        }
        if (clips.isEmpty()) {
            Toast.makeText(this, "Ainda não há vídeos do Cold Clipador na galeria.", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = clips.map { clip ->
            val sizeMb = clip.sizeBytes / (1024.0 * 1024.0)
            "${clip.displayName} • %.1f MB".format(sizeMb)
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Vídeos salvos (${clips.size}/100)")
            .setItems(labels) { _, which ->
                val selected = clips[which]
                AlertDialog.Builder(this)
                    .setMessage("Excluir ${selected.displayName}?")
                    .setNegativeButton("Cancelar", null)
                    .setPositiveButton("Excluir") { _, _ ->
                        val removed = try { repository.delete(selected) } catch (_: Exception) { false }
                        Toast.makeText(
                            this,
                            if (removed) "Vídeo excluído." else "Não foi possível excluir o vídeo.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    .show()
            }
            .setPositiveButton("Fechar", null)
            .show()
    }

    @Deprecated("Uses the platform screen-capture consent result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            statusLabel?.text = "Permissão de captura não concedida."
            return
        }

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        // Use standard landscape 16:9 encoder sizes for the selected quality.
        // Deriving width from a 20:9 phone panel (for example 1600x720) can
        // make a valid 720p60 profile look unsupported to the device encoder.
        val selectedHeight = when (preferences.getString("resolution", "480p")) {
            "720p" -> 720
            "1080p" -> 1080
            "2K" -> 1440
            else -> 480
        }
        val outputHeight = selectedHeight
        val outputWidth = selectedHeight * 16 / 9
        val fps = preferences.getString("fps", "30")?.toIntOrNull() ?: 30
        val legacyBitrate = (preferences.getString("bitrate", "4 Mbps") ?: "4 Mbps")
            .substringBefore(" ").toIntOrNull() ?: 4
        val bitrate = preferences.getInt("bitrate_mbps", legacyBitrate)
            .coerceIn(4, 100) * 1_000_000

        // Preserve resolution and FPS; only lower bitrate if the codec rejects it.
        var supportedEncoder = try {
            EncoderCapabilityChecker.findSupportedAvcEncoder(outputWidth, outputHeight, fps, bitrate)
        } catch (error: Exception) { null }
        if (supportedEncoder == null) {
            for (candidateMbps in (bitrate / 1_000_000 - 1) downTo 4) {
                supportedEncoder = try {
                    EncoderCapabilityChecker.findSupportedAvcEncoder(
                        outputWidth, outputHeight, fps, candidateMbps * 1_000_000
                    )
                } catch (error: Exception) { null }
                if (supportedEncoder != null) break
            }
        }
        if (supportedEncoder == null) {
            statusLabel?.text = "O aparelho não confirmou suporte para essa resolução e FPS."
            Toast.makeText(
                this,
                "O encoder não confirmou essa resolução e FPS. Nenhuma gravação foi iniciada.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val acceptedBitrate = supportedEncoder.bitrate
        if (acceptedBitrate != bitrate) {
            preferences.edit().putInt("bitrate_mbps", acceptedBitrate / 1_000_000).apply()
            Toast.makeText(
                this,
                "Resolução e FPS mantidos. Bitrate ajustado para " +
                    "${acceptedBitrate / 1_000_000} Mbps, aceito pelo encoder.",
                Toast.LENGTH_LONG
            ).show()
        }

        val serviceIntent = Intent(this, CaptureService::class.java).apply {
            action = CaptureService.ACTION_START
            putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
            putExtra(CaptureService.EXTRA_RESULT_DATA, data)
            putExtra(CaptureService.EXTRA_WIDTH, outputWidth)
            putExtra(CaptureService.EXTRA_HEIGHT, outputHeight)
            putExtra(CaptureService.EXTRA_FPS, fps)
            putExtra(CaptureService.EXTRA_BITRATE, acceptedBitrate)
            putExtra(CaptureService.EXTRA_CODEC_NAME, supportedEncoder.codecName)
            val audioMode = when (preferences.getString("audio_mode", "Interno")) {
                "Microfone" -> AudioMode.MICROPHONE
                "Interno + microfone" -> AudioMode.INTERNAL_AND_MICROPHONE
                else -> AudioMode.INTERNAL
            }
            putExtra(CaptureService.EXTRA_AUDIO_MODE, audioMode.name)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent)
            else startService(serviceIntent)
            statusLabel?.text = "Solicitação de gravação enviada. Confira a notificação."
        } catch (error: Exception) {
            statusLabel?.text = "Não foi possível iniciar: ${error.message ?: "erro do Android"}"
            Toast.makeText(this, "Falha ao iniciar a captura.", Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        private const val REQUEST_CAPTURE = 7204
        private const val REQUEST_AUDIO_PERMISSION = 7205
    }
}
