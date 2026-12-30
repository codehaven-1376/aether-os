package com.aetheros.common

import android.util.Log

/**
 * Audit trail for every automated action. Sanitizes before writing:
 * credential-looking values and long digit runs (PIN / OTP / card numbers)
 * never reach the log.
 */
object AuditLogger {

    private const val TAG = "AetherAudit"
    private val digitRun = Regex("\\d{4,}")
    private val secretPair = Regex(
        "(?i)(password|passwd|pin|otp|token|secret|api[_-]?key)\\s*[:=]\\s*\\S+",
    )

    fun sanitize(message: String): String =
        message
            .replace(secretPair) { "${it.groupValues[1]}=***" }
            .replace(digitRun, "***")

    fun log(event: String, message: String) {
        Log.i(TAG, "${sanitize(event)}: ${sanitize(message)}")
    }
}
