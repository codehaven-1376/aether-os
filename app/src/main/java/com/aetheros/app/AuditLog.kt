package com.aetheros.app

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persistent audit trail of real user/automation events, newest first.
 * Callers record short factual events only - never passwords, OTPs, API
 * keys, or prompt/transcript content.
 */
object AuditLog {

    private const val PREFS = "aether_audit"
    private const val KEY_ENTRIES = "entries"
    private const val MAX_ENTRIES = 100

    @Synchronized
    fun record(context: Context, event: String) {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val existing = prefs.getString(KEY_ENTRIES, "") ?: ""
        val lines = (listOf("$time  $event") +
            existing.split("\n").filter { it.isNotBlank() })
            .take(MAX_ENTRIES)
        prefs.edit().putString(KEY_ENTRIES, lines.joinToString("\n")).apply()
    }

    fun recent(context: Context, limit: Int = 20): List<String> {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_ENTRIES, "") ?: ""
        return raw.split("\n").filter { it.isNotBlank() }.take(limit)
    }
}
