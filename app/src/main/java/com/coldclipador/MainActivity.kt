package com.coldclipador

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView

class MainActivity : Activity() {
    private val preferences by lazy { getSharedPreferences("capture_settings", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(24, 32, 24, 24)
        }

        fun label(value: String, size: Float = 18f) {
            root.addView(TextView(this).apply {
                text = value
                textSize = size
                setPadding(0, 12, 0, 8)
            })
        }

        fun setting(title: String, key: String, values: List<String>, defaultValue: String) {
            label(title)
            val spinner = Spinner(this)
            spinner.adapter = ArrayAdapter(
                this,
                android.R.layout.simple_spinner_dropdown_item,
                values
            )
            val saved = preferences.getString(key, defaultValue) ?: defaultValue
            val initial = values.indexOf(saved).let { if (it >= 0) it else 0 }
            spinner.setSelection(initial, false)
            spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                override fun onItemSelected(
                    parent: AdapterView<*>?,
                    view: View?,
                    position: Int,
                    id: Long
                ) {
                    preferences.edit().putString(key, values[position]).apply()
                }
            }
            root.addView(spinner)
        }

        label("COLD CLIPADOR", 26f)
        label("Gravador de tela leve", 15f)
        setting("Resolução", "resolution", listOf("480p", "720p", "1080p", "2K"), "480p")
        setting(
            "Duração do clipe",
            "clip_duration",
            listOf("30 segundos", "60 segundos", "2 minutos", "5 minutos"),
            "30 segundos"
        )
        setting(
            "Áudio",
            "audio_mode",
            listOf("Áudio interno", "Microfone", "Interno + microfone"),
            "Áudio interno"
        )
        setting(
            "Máximo de clipes guardados",
            "max_saved_clips",
            listOf("10", "25", "50", "100"),
            "100"
        )
        label("Modos", 20f)
        label("Clipe retroativo — em desenvolvimento", 14f)
        label("Gravação manual — em desenvolvimento", 14f)
        label("Bolinha flutuante — em desenvolvimento", 14f)
        label("Esta versão salva as preferências, mas ainda não grava vídeos.", 13f)
        setContentView(root)
    }
}
