package com.aetheros.common

/**
 * App-level pattern alternative labels, shared by LoginBrain
 * (decision) and the accessibility service (guarded identity
 * click on the app's own "use pattern instead" button), so both
 * enforce the same list. The button tap only OPENS the app's
 * pattern grid; connecting dots is identity-action only (see
 * PatternBrain) — no coordinate drawing anywhere.
 */
object PatternAlternative {

    private val phrases = listOf(
        "use pattern", "enter pattern", "pattern instead",
        "draw pattern", "unlock pattern", "pattern lock",
        "پیٹرن استعمال", "پیٹرن بنائیں",
    )

    /** True only for an app pattern-alternative label. */
    fun isAlternativeLabel(text: String?): Boolean {
        val label = text?.lowercase()?.trim().orEmpty()
        if (label.isEmpty()) return false
        return phrases.any { label.contains(it) }
    }

    /** First pattern-alternative label among visible texts. */
    fun findLabel(texts: List<String>): String? =
        texts.firstOrNull { isAlternativeLabel(it) }
}
