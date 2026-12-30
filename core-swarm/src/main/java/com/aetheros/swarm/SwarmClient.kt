package com.aetheros.swarm

import android.content.Context
import com.aetheros.common.KeystoreCrypto
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Client for the OpenAI-compatible providers in [SwarmProvider].
 *
 * API keys are user-supplied, encrypted with [KeystoreCrypto] (Android
 * Keystore backed, from core-common) and stored in the
 * `aether_swarm_keys` SharedPreferences. Keys are never logged, never
 * put in error messages, and only ever sent as the Bearer token to the
 * provider they belong to.
 */
class SwarmClient(
    context: Context,
    private val crypto: KeystoreCrypto = KeystoreCrypto(),
) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Saves [key] for [provider], encrypted. A blank key clears instead. */
    fun saveKey(provider: SwarmProvider, key: String) {
        val trimmed = key.trim()
        if (trimmed.isEmpty()) {
            clearKey(provider)
            return
        }
        prefs.edit().putString(provider.name, crypto.encrypt(trimmed)).apply()
    }

    fun hasKey(provider: SwarmProvider): Boolean =
        !prefs.getString(provider.name, null).isNullOrBlank()

    fun clearKey(provider: SwarmProvider) {
        prefs.edit().remove(provider.name).apply()
    }

    private fun loadKey(provider: SwarmProvider): String? {
        val stored = prefs.getString(provider.name, null) ?: return null
        if (stored.isBlank()) return null
        return try {
            crypto.decrypt(stored).takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            // Keystore entry gone/corrupt: behave as "no key" rather than crash.
            null
        }
    }

    /**
     * Sends one chat request. Never throws for provider/network problems —
     * failures come back as [SwarmResponse.error] with an honest reason
     * (including "No API key saved for X" before any network traffic).
     */
    suspend fun chat(request: SwarmRequest): SwarmResponse = withContext(Dispatchers.IO) {
        val provider = request.provider
        val startNanos = System.nanoTime()
        fun latencyMs(): Long = (System.nanoTime() - startNanos) / 1_000_000L

        val key = loadKey(provider)
            ?: return@withContext SwarmResponse(
                provider = provider,
                text = "",
                latencyMs = latencyMs(),
                error = "No API key saved for ${provider.displayName}",
            )

        val body = buildString {
            append("{\"model\":\"").append(SwarmJson.escape(request.model)).append("\",")
            append("\"messages\":[")
            append("{\"role\":\"system\",\"content\":\"")
            append(SwarmJson.escape(request.systemPrompt)).append("\"},")
            append("{\"role\":\"user\",\"content\":\"")
            append(SwarmJson.escape(request.prompt)).append("\"}")
            append("]}")
        }

        var connection: HttpURLConnection? = null
        try {
            connection = (URL(provider.endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Authorization", "Bearer $key")
            }
            connection.outputStream.use { out ->
                out.write(body.toByteArray(Charsets.UTF_8))
            }

            val status = connection.responseCode
            val stream = if (status in 200..299) {
                connection.inputStream
            } else {
                connection.errorStream
            }
            val responseBody = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                ?: ""

            if (status in 200..299) {
                val content = SwarmJson.extractContent(responseBody)
                if (content.isNullOrBlank()) {
                    SwarmResponse(
                        provider = provider,
                        text = "",
                        latencyMs = latencyMs(),
                        error = "Empty or unparseable response from " +
                            "${provider.displayName} (HTTP $status)",
                    )
                } else {
                    SwarmResponse(
                        provider = provider,
                        text = content,
                        latencyMs = latencyMs(),
                        error = null,
                    )
                }
            } else {
                val detail = SwarmJson.extractMessage(responseBody)
                    ?: responseBody.trim().take(MAX_ERROR_DETAIL_CHARS)
                SwarmResponse(
                    provider = provider,
                    text = "",
                    latencyMs = latencyMs(),
                    error = if (detail.isBlank()) {
                        "HTTP $status from ${provider.displayName}"
                    } else {
                        "HTTP $status from ${provider.displayName}: $detail"
                    },
                )
            }
        } catch (e: Exception) {
            SwarmResponse(
                provider = provider,
                text = "",
                latencyMs = latencyMs(),
                error = "${e.javaClass.simpleName}: ${e.message ?: "request failed"}",
            )
        } finally {
            connection?.disconnect()
        }
    }

    private companion object {
        const val PREFS_NAME = "aether_swarm_keys"
        const val TIMEOUT_MS = 60_000
        const val MAX_ERROR_DETAIL_CHARS = 300
    }
}
