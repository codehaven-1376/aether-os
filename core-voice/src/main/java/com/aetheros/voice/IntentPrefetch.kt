package com.aetheros.voice

/**
 * Stage-1 (fast, ~300 ms budget) intent guess produced from a partial ASR
 * transcript while the user is still speaking. It exists so the rest of the
 * system can prefetch / pre-warm whatever the likely command needs before the
 * final transcript and speaker verification (stage 2) complete.
 *
 * [confidence] is in 0f..1f. A guess is never an authorisation on its own;
 * [VoiceGate] decides whether a command may actually run.
 */
data class IntentGuess(
    val intent: String,
    val confidence: Float,
)

/** Produces a fast intent guess from a (possibly partial) transcript. */
interface IntentPrefetch {
    fun prefetch(partialTranscript: String): IntentGuess
}

/**
 * Keyword-based [IntentPrefetch] covering the core navigation commands in
 * English and Roman Urdu (plus a few Urdu-script forms):
 *
 *  - click  : click, tap, dabao, press
 *  - open   : open, kholo, launch, chalao
 *  - stop   : stop, ruko, band karo, roko
 *  - back   : back, wapas, peeche
 *  - scroll : scroll, neeche, upar
 *  - delete : delete, mitao, hatao        (destructive)
 *  - pay    : pay, payment, ada karo      (destructive)
 *  - send   : send, bhejo                 (destructive)
 *
 * Destructive intents are mapped here as well so [VoiceGate] can force a
 * confirmation step for them. Confidence reflects match quality: an exact
 * keyword/phrase match scores high, a prefix match against a partial word
 * (mid-utterance transcript, e.g. "kho" for "kholo") scores lower, and no
 * match yields intent "unknown" with low confidence.
 */
class KeywordIntentPrefetch : IntentPrefetch {

    private data class Rule(val intent: String, val keywords: List<String>, val destructive: Boolean)

    private val rules: List<Rule> = listOf(
        Rule("click", listOf("click", "tap", "dabao", "press", "دباؤ"), destructive = false),
        Rule("open", listOf("open", "kholo", "launch", "chalao", "کھولو"), destructive = false),
        Rule("stop", listOf("stop", "band karo", "ruko", "roko", "بند کرو", "رکو"), destructive = false),
        Rule("back", listOf("back", "wapas", "peeche", "واپس"), destructive = false),
        Rule("scroll", listOf("scroll", "neeche", "neechay", "upar", "نیچے", "اوپر"), destructive = false),
        Rule("delete", listOf("delete", "mitao", "hatao", "مٹاؤ"), destructive = true),
        Rule("pay", listOf("pay", "payment", "ada karo", "adaigi"), destructive = true),
        Rule("send", listOf("send", "bhejo", "بھیجو"), destructive = true),
    )

    override fun prefetch(partialTranscript: String): IntentGuess {
        val normalized = normalize(partialTranscript)
        if (normalized.isEmpty()) return IntentGuess(INTENT_UNKNOWN, 0f)

        val tokens = normalized.split(' ')
        var best = IntentGuess(INTENT_UNKNOWN, UNKNOWN_CONFIDENCE)

        for (rule in rules) {
            for (keyword in rule.keywords) {
                val confidence = matchConfidence(normalized, tokens, keyword, rule.destructive)
                if (confidence > best.confidence) {
                    best = IntentGuess(rule.intent, confidence)
                }
            }
        }
        return best
    }

    private fun matchConfidence(
        normalized: String,
        tokens: List<String>,
        keyword: String,
        destructive: Boolean,
    ): Float {
        // Destructive matches score slightly higher so that a command mixing a
        // destructive verb with a benign one (e.g. "open karo aur delete karo")
        // is classified by its destructive part and forced through confirmation.
        val exact = if (destructive) 0.95f else 0.9f
        val prefix = if (destructive) 0.6f else 0.55f

        return when {
            // Whole phrase present as whole words, e.g. "band karo" in
            // "video band karo abhi".
            keyword.contains(' ') && " $normalized ".contains(" $keyword ") -> exact
            // Single keyword present as a whole word.
            tokens.contains(keyword) -> exact
            // Partial transcript: the last spoken token is a prefix of the
            // keyword (user is mid-word), e.g. "kho" -> "kholo".
            tokens.last().length >= MIN_PREFIX_LENGTH &&
                keyword.startsWith(tokens.last()) -> prefix
            else -> 0f
        }
    }

    private fun normalize(text: String): String =
        text.lowercase()
            .replace(Regex("[^\\p{L}\\p{N} ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    companion object {
        const val INTENT_UNKNOWN = "unknown"
        private const val UNKNOWN_CONFIDENCE = 0.1f
        private const val MIN_PREFIX_LENGTH = 3
    }
}
