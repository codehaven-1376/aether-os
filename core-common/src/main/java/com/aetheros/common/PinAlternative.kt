package com.aetheros.common

/**
 * Typed PIN/password alternative labels (owner order): when an
 * app's fingerprint lock screen also offers a typed PIN or
 * password option, go that way so the user is not disturbed for
 * their finger. Pattern drawing is never an alternative here:
 * labels offering only a pattern are refused by construction.
 * Shared by LoginBrain (decision) and the accessibility service
 * (guarded identity click), so both enforce the same list.
 */
object PinAlternative {

    private val phrases = listOf(
        "use pin", "enter pin", "pin instead", "use app pin",
        "use password", "enter password", "password instead",
        "use passcode", "passcode instead",
        "sign in with password", "login with password",
        "log in with password", "use pin/password",
        "pin/password", "use pin or password",
        "پن استعمال", "پاس ورڈ استعمال",
    )

    /**
     * True only for a typed PIN/password alternative label.
     * A label offering a pattern (without PIN/password) is never
     * an alternative: no pattern drawing, ever.
     */
    fun isAlternativeLabel(text: String?): Boolean {
        val label = text?.lowercase()?.trim().orEmpty()
        if (label.isEmpty()) return false
        val typed = label.contains("pin") ||
            label.contains("password") || label.contains("passcode") ||
            label.contains("پن") || label.contains("پاس ورڈ")
        if (label.contains("pattern") && !typed) return false
        return phrases.any { label.contains(it) }
    }

    /** First alternative label among visible texts, or null. */
    fun findLabel(texts: List<String>): String? =
        texts.firstOrNull { isAlternativeLabel(it) }
}
