package com.coldclipador

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView

class MainActivity : Activity() {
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
        fun choice(values: List<String>) {
            root.addView(Spinner(this).apply {
                adapter = ArrayAdapter(this@MainActivity,
                    android.R.layout.simple_spinner_dropdown_item, values)
            })
        }
        label("COLD CLIPADOR", 26f)
        label("Gravador de tela leve", 15f)
        label("Resolução")
        choice(listOf("480p", "720p", "1080p", "2K"))
        label("Duração do clipe")
        choice(listOf("30 segundos", "60 segundos", "2 minutos", "5 minutos"))
        label("Áudio")
        choice(listOf("Áudio interno", "Microfone", "Interno + microfone"))
        label("Modos", 20f)
        label("Clipe retroativo — em desenvolvimento", 14f)
        label("Gravação manual — em desenvolvimento", 14f)
        label("Bolinha flutuante — em desenvolvimento", 14f)
        label("Esta é uma versão inicial; ainda não grava vídeos.", 13f)
        setContentView(root)
    }
}
