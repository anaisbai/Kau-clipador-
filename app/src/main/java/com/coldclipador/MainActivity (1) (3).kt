package com.coldclipador

import com.coldclipador.SupabaseControl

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
import android.widget.ScrollView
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showControlLoading()
        Thread({
            val allowed = try {
                SupabaseControl.isAllowed(SupabaseControl.fetchStatus())
            } catch (error: Exception) {
                android.util.Log.e("ColdClipControl", "Não foi possível verificar o controle remoto", error)
                false
            }
            runOnUiThread {
                if (allowed) {
                    buildMainUi()
                } else {
                    showBlockedScreen()
                }
            }
        }, "ColdClip-InitialControlCheck").start()
    }

    private fun showControlLoading() {
        setContentView(TextView(this).apply {
            text = "Verificando autorização..."
            textSize = 18f
            gravity = Gravity.CENTER
        })
    }

    private fun showBlockedScreen() {
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(32, 32, 32, 32)
            addView(TextView(this@MainActivity).apply {
                text = "APLICATIVO DESATIVADO"
                textSize = 23f
                gravity = Gravity.CENTER
            })
            addView(TextView(this@MainActivity).apply {
                text = "O acesso ao Cold Clipador está bloqueado pelo controle remoto."
                textSize = 16f
                gravity = Gravity.CENTER
                setPadding(0, 16, 0, 0)
            })
        })
    }

    private fun buildMainUi() {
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

        // Botões que só fazem sentido na gravação manual.
        val manualOnly = mutableListOf<View>()
        fun applyMode(mode: String) {
            manualOnly.forEach { it.visibility = if (mode == MODE_MANUAL) View.VISIBLE else View.GONE }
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
                    if (key == KEY_MODE) applyMode(values[position])
                }
            }
            root.addView(spinner)
        }

        label("COLD CLIPADOR", 26f)
        label("Gravação de tela, áudio e clipes retroativos", 15f)
        setting("Modo", KEY_MODE, listOf(MODE_CLIP, MODE_MANUAL), MODE_CLIP)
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
                    openOverlaySettings()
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
            // A tela inicial não bloqueia a abertura. O CaptureService consulta
            // o Supabase durante a captura, em intervalos de 5 segundos.
            setOnClickListener { startCaptureFlow() }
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
        manualOnly.add(pause)

        val resume = Button(this).apply {
            text = "Retomar gravação"
            setOnClickListener {
                startService(Intent(this@MainActivity, CaptureService::class.java).setAction(CaptureService.ACTION_RESUME))
                statusLabel?.text = "Retomada solicitada."
            }
        }
        root.addView(resume)
        manualOnly.add(resume)

        val stop = Button(this).apply {
            text = "Encerrar e tirar a bolinha"
            setOnClickListener {
                startService(Intent(this@MainActivity, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
                statusLabel?.text = "Encerrando."
            }
        }
        root.addView(stop)
        statusLabel = label("Pronto. Configure o áudio e inicie a captura.", 14f)
        label("Escolha áudio interno, microfone ou os dois. A captura interna depende das regras do Android e do aplicativo/jogo; alguns sons podem ser bloqueados.", 13f)
        applyMode(preferences.getString(KEY_MODE, MODE_CLIP) ?: MODE_CLIP)
        // Rolagem para os botões de baixo não ficarem escondidos em telas menores.
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun startCaptureFlow() {
        if (CaptureService.isActive) {
            Toast.makeText(
                this,
                "Já está ativo. Toque em Encerrar antes de iniciar de novo.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        // Sem esta permissão a gravação começaria sem nenhuma bolinha.
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Na lista, toque em Cold Clipador, ative a permissão e volte para Iniciar.",
                Toast.LENGTH_LONG
            ).show()
            openOverlaySettings()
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

    private fun openOverlaySettings() {
        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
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
        val sourceLong = maxOf(metrics.widthPixels, metrics.heightPixels)
        val sourceShort = minOf(metrics.widthPixels, metrics.heightPixels)
        val selectedShort = when (preferences.getString("resolution", "480p")) {
            "720p" -> 720
            "1080p" -> 1080
            "2K" -> 1440
            else -> 480
        }
        val wantedFps = preferences.getString("fps", "30")?.toIntOrNull() ?: 30
        val legacyBitrate = (preferences.getString("bitrate", "4 Mbps") ?: "4 Mbps")
            .substringBefore(" ").toIntOrNull() ?: 4
        val wantedBitrate = preferences.getInt("bitrate_mbps", legacyBitrate)
            .coerceIn(4, 100) * 1_000_000

        // Usa exatamente o que foi escolhido: resolução, FPS e bitrate nunca são reduzidos sozinhos.
        // Só a largura tem alternativa (proporção da tela ou 16:9), com a mesma altura.
        // As larguras são múltiplas de 16, que os encoders de hardware costumam exigir.
        val widths = listOf(
            selectedShort * 16 / 9 / 16 * 16
        ).distinct()
        val encoder = EncoderCapabilityChecker.findForcedAvcEncoder(widths, selectedShort, wantedFps, wantedBitrate)
        if (encoder == null) {
            val refused = "O celular recusou ${selectedShort}p, $wantedFps FPS, " +
                "${wantedBitrate / 1_000_000} Mbps. Nada foi trocado sozinho."
            statusLabel?.text = refused
            Toast.makeText(this, refused, Toast.LENGTH_LONG).show()
            return
        }
        val manualMode = preferences.getString(KEY_MODE, MODE_CLIP) == MODE_MANUAL
        var summary = "${encoder.width}x${encoder.height}, ${encoder.frameRate} FPS, " +
            "${encoder.bitrate / 1_000_000} Mbps"
        if (encoder.bitrate > encoder.declaredMaxBitrate) {
            summary += "; o celular declara máximo de ${encoder.declaredMaxBitrate / 1_000_000} Mbps"
        }
        if (!encoder.constantBitrate) summary += "; sem bitrate constante"
        if (!encoder.hardwareAccelerated) summary += "; codificador por software, pode travar"

        val serviceIntent = Intent(this, CaptureService::class.java).apply {
            action = CaptureService.ACTION_START
            putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
            putExtra(CaptureService.EXTRA_RESULT_DATA, data)
            putExtra(CaptureService.EXTRA_WIDTH, encoder.width)
            putExtra(CaptureService.EXTRA_HEIGHT, encoder.height)
            putExtra(CaptureService.EXTRA_FPS, encoder.frameRate)
            putExtra(CaptureService.EXTRA_BITRATE, encoder.bitrate)
            putExtra(CaptureService.EXTRA_CONSTANT_BITRATE, encoder.constantBitrate)
            putExtra(CaptureService.EXTRA_CODEC_NAME, encoder.codecName)
            val audioMode = when (preferences.getString("audio_mode", "Interno")) {
                "Microfone" -> AudioMode.MICROPHONE
                "Interno + microfone" -> AudioMode.INTERNAL_AND_MICROPHONE
                else -> AudioMode.INTERNAL
            }
            putExtra(CaptureService.EXTRA_AUDIO_MODE, audioMode.name)
            putExtra(CaptureService.EXTRA_MANUAL_MODE, manualMode)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent)
            else startService(serviceIntent)
            statusLabel?.text = if (manualMode) {
                "Pronto ($summary). Toque na bolinha REC para começar a gravar."
            } else {
                "Gravando ($summary). Toque em CLIP para salvar os últimos 30 s."
            }
        } catch (error: Exception) {
            statusLabel?.text = "Não foi possível iniciar: ${error.message ?: "erro do Android"}"
            Toast.makeText(this, "Falha ao iniciar a captura.", Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        private const val KEY_MODE = "capture_mode"
        private const val MODE_CLIP = "Clipe 30 segundos"
        private const val MODE_MANUAL = "Manual"
        private const val REQUEST_CAPTURE = 7204
        private const val REQUEST_AUDIO_PERMISSION = 7205
    }
}