package com.coldclipador

import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL

/**
 * Read-only remote control for the Android recorder.
 * The publishable key is intended for public mobile clients; database access is
 * restricted by the app_control table's RLS SELECT policy.
 */
object SupabaseControl {
    private const val PROJECT_URL = "https://kkiqfepxrkdjkjknnjoz.supabase.co"
    private const val PUBLISHABLE_KEY = "sb_publishable_Dame9qzZt-41FOlDOVPKLA_shg1XiRS"

    @Throws(Exception::class)
    fun fetchStatus(): String {
        val endpoint = "$PROJECT_URL/rest/v1/app_control?select=status&order=id.desc&limit=1"
        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 8_000
            setRequestProperty("apikey", PUBLISHABLE_KEY)
            setRequestProperty("Authorization", "Bearer $PUBLISHABLE_KEY")
            setRequestProperty("Accept", "application/json")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) {
                val detail = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                throw IllegalStateException("Supabase HTTP $code: $detail")
            }
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val rows = JSONArray(body)
            if (rows.length() == 0) throw IllegalStateException("Nenhum status encontrado em app_control.")
            return rows.getJSONObject(0).optString("status", "").trim()
                .ifEmpty { throw IllegalStateException("Status remoto vazio.") }
        } finally {
            connection.disconnect()
        }
    }

    fun isAllowed(status: String): Boolean {
        return status.equals("active", ignoreCase = true) ||
            status.equals("ativo", ignoreCase = true) ||
            status.equals("enabled", ignoreCase = true)
    }
}
