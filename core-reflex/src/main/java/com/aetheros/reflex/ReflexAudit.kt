package com.aetheros.reflex

import com.aetheros.common.AuditLogger

/**
 * Single audit entry point for the reflex layer.
 *
 * Every real action event is recorded here: gate decisions (allowed/blocked with
 * reasons), gesture dispatch and refusals, kill-switch transitions, and
 * post-action verification results. Details are sanitized before they reach
 * [AuditLogger]: credential-looking values, long digit runs (PIN / OTP / card
 * numbers), and email addresses are redacted, control characters are stripped,
 * and entries are truncated. Screen text itself is never logged.
 *
 * Auditing must never break the reflex path: if the audit sink throws (e.g. disk
 * full), the action result stands and the failure is swallowed here rather than
 * crashing an in-flight gesture.
 */
internal object ReflexAudit {

    private const val MAX_DETAIL_LENGTH = 300

    private val CREDENTIAL_REGEX = Regex(
        """(?i)\b(password|passwd|pin|otp|token|secret|api[_-]?key)\b\s*[:=]\s*\S+"""
    )
    private val LONG_DIGITS_REGEX = Regex("""\d{4,}""")
    private val EMAIL_REGEX = Regex("""[\w.+-]+@[\w-]+\.[\w.-]+""")
    private val CONTROL_REGEX = Regex("""[\p{Cntrl}]""")
    private val WHITESPACE_REGEX = Regex("""\s+""")

    fun event(name: String, details: String) {
        try {
            AuditLogger.log(name, sanitize(details))
        } catch (t: Throwable) {
            // Audit sink failure must never crash or block an action.
        }
    }

    /** Redacts secrets/PII-shaped content and bounds the length. Pure function. */
    fun sanitize(raw: String): String {
        var clean = raw
        clean = CREDENTIAL_REGEX.replace(clean) { "${it.groupValues[1]}=<redacted>" }
        clean = EMAIL_REGEX.replace(clean, "<email>")
        clean = LONG_DIGITS_REGEX.replace(clean, "<digits>")
        clean = CONTROL_REGEX.replace(clean, " ")
        clean = WHITESPACE_REGEX.replace(clean, " ").trim()
        return if (clean.length > MAX_DETAIL_LENGTH) {
            clean.substring(0, MAX_DETAIL_LENGTH) + "..."
        } else {
            clean
        }
    }
}
