package com.aetheros.app.chat

import kotlin.math.sqrt

enum class SemanticIntent {
    STOP, OPEN_APP, TAP, BACK, HOME, SCROLL_DOWN, SCROLL_UP, DESTRUCTIVE, QUESTION,
    SCREEN_QUESTION,
}

data class SemanticResult(
    val intent: SemanticIntent,
    /** App name / tap target when the intent carries one. */
    val target: String?,
    val confidence: Float,
    /** True when meaning was too unclear to act; ask, never guess. */
    val needsClarification: Boolean,
)

/**
 * Meaning-based intent understanding. There are no fixed command words:
 * the user speaks naturally in Urdu script, Roman Urdu, English or a mix,
 * and the utterance is matched by embedding similarity against many
 * paraphrase prototypes per intent. When a swarm LLM key is saved the
 * router asks the LLM first (structured JSON); this classifier is the
 * offline fallback and the safety net.
 *
 * Embedding: hashed word unigrams/bigrams + character n-grams, L2
 * normalised, cosine similarity. For slot intents (open/tap) every
 * contiguous span is tried as the target and the remainder is scored, so
 * "zara whatsapp kholna" and "please launch the camera" both resolve.
 */
object SemanticIntentClassifier {

    private const val DIMENSIONS = 1024
    private const val MIN_CONFIDENCE = 0.38f
    private const val MIN_SLOT_CONFIDENCE = 0.58f
    private const val MIN_MARGIN = 0.03f

    private val prototypes: Map<SemanticIntent, List<String>> = mapOf(
        SemanticIntent.STOP to listOf(
            "stop", "please stop", "stop it", "stop now", "that is enough",
            "enough", "no more", "cancel", "cancel it", "halt",
            "ruko", "ruk jao", "ruk ja", "band karo", "band kar do",
            "bas karo", "bas bas", "mat karo", "rehne do", "choro",
            "rok do", "ab nahi", "stop karo", "stop kar do", "cancel karo",
            "رکو", "رک جاؤ", "بند کرو", "بند کر دو", "بس کرو", "مت کرو",
            "رہنے دو", "چھوڑو", "روک دو", "اب نہیں", "بس",
        ),
        SemanticIntent.OPEN_APP to listOf(
            "open {app}", "launch {app}", "start {app}", "please open {app}",
            "please launch {app}", "open the {app}", "launch the {app}",
            "go to {app}", "take me to {app}", "show {app}", "i want {app}",
            "{app} kholo", "{app} khol do", "{app} open karo",
            "{app} open kar do", "{app} chalao", "{app} launch karo",
            "{app} shuru karo", "{app} on karo", "{app} par jao",
            "{app} mein jao", "{app} dikhao", "mujhe {app} chahiye",
            "zara {app} kholna", "{app} kholna hai", "{app} use karna hai",
            "{app} کھولو", "کھولو {app}", "{app} کھول دو", "{app} چلاؤ",
            "{app} شروع کرو", "مجھے {app} چاہیے", "{app} دکھاؤ",
        ),
        SemanticIntent.TAP to listOf(
            "tap {target}", "press {target}", "click {target}",
            "select {target}", "choose {target}", "hit {target}",
            "{target} dabao", "{target} daba do", "{target} ko dabao",
            "{target} press karo", "{target} click karo",
            "{target} par click karo", "{target} par tap karo",
            "{target} wala button dabao", "zara {target} dabana",
            "{target} select karo", "{target} choose karo",
            "{target} دباؤ", "{target} دبا دو", "{target} کو دباؤ",
        ),
        SemanticIntent.BACK to listOf(
            "back", "go back", "back please", "previous screen",
            "wapas", "wapis", "wapas jao", "peeche jao", "back karo",
            "pichli screen", "واپس", "واپس جاؤ", "پیچھے جاؤ",
        ),
        SemanticIntent.HOME to listOf(
            "home", "go home", "home screen", "main screen",
            "ghar", "home jao", "home par jao", "main screen par jao",
            "گھر", "ہوم", "ہوم پر جاؤ",
        ),
        SemanticIntent.SCROLL_DOWN to listOf(
            "scroll down", "scroll", "neeche", "neeche scroll karo",
            "neeche jao", "aur neeche", "down karo", "page down",
            "نیچے", "نیچے جاؤ", "نیچے سکرول کرو",
        ),
        SemanticIntent.SCROLL_UP to listOf(
            "scroll up", "upar", "upar scroll karo", "upar jao",
            "aur upar", "page up", "اوپر", "اوپر جاؤ", "اوپر سکرول کرو",
        ),
        SemanticIntent.DESTRUCTIVE to listOf(
            "delete", "delete karo", "delete kar do", "mitao", "hatao",
            "remove karo", "delete {target}", "{target} delete karo",
            "{target} delete kar do", "{target} mitao", "{target} hatao",
            "{target} bhejo", "send {target}",
            "pay karo", "payment karo", "ada karo", "send karo",
            "bhejo", "message bhejo", "transfer karo", "paise bhejo",
            "حذف کرو", "مٹاؤ", "ہٹاؤ", "بھیجو", "ادا کرو",
        ),
        SemanticIntent.SCREEN_QUESTION to listOf(
            "screen par kya hai", "screen pe kya hai", "screen par kya dikh raha hai",
            "ye screen par kya hai", "is screen par kya hai", "screen batao",
            "screen par kya likha hai", "ye kya dikh raha hai", "kya nazar aa raha hai",
            "what is on the screen", "what is on my screen", "describe the screen",
            "what do you see", "what is showing", "read the screen",
            "اسکرین پر کیا ہے", "اسکرین پر کیا دکھ رہا ہے", "یہ کیا دکھ رہا ہے",
            "اسکرین بتاؤ", "اسکرین پر کیا لکھا ہے",
        ),
        SemanticIntent.QUESTION to listOf(
            "kya", "kaise", "kyun", "kab", "kahan", "batao", "samjhao",
            "what", "how", "why", "when", "where", "tell me", "explain",
            "کیا", "کیسے", "کیوں", "کب", "کہاں", "بتاؤ", "سمجھاؤ",
        ),
    )

    private val prototypeVectors: Map<SemanticIntent, List<FloatArray>> by lazy {
        prototypes.mapValues { (_, phrases) ->
            phrases.map {
                embed(it.replace("{app}", "").replace("{target}", ""))
            }
        }
    }

    fun classify(rawText: String): SemanticResult {
        val text = normalize(rawText)
        if (text.isBlank()) {
            return SemanticResult(SemanticIntent.QUESTION, null, 0f, true)
        }
        val tokens = text.split(' ').filter { it.isNotBlank() }

        var bestIntent = SemanticIntent.QUESTION
        var bestScore = -1f
        var bestTarget: String? = null
        var secondScore = -1f

        for ((intent, vectors) in prototypeVectors) {
            var intentBest = -1f
            var intentTarget: String? = null
            if (intent == SemanticIntent.OPEN_APP || intent == SemanticIntent.TAP ||
                intent == SemanticIntent.DESTRUCTIVE
            ) {
                // Try every contiguous span as the slot value.
                for (start in tokens.indices) {
                    for (end in start + 1..minOf(tokens.size, start + 4)) {
                        val remainder = (tokens.subList(0, start) +
                            tokens.subList(end, tokens.size)).joinToString(" ")
                        if (remainder.isBlank()) continue
                        // Slot intents pay a small penalty: a bare verb
                        // match must not outvote a whole-utterance intent.
                        val score = (maxCosine(embed(remainder), vectors) -
                            0.04f * (end - start - 1)) * 0.9f
                        val candidate = tokens.subList(start, end)
                            .joinToString(" ")
                        val better = score > intentBest + 0.001f ||
                            (kotlin.math.abs(score - intentBest) <= 0.001f &&
                                (intentTarget == null ||
                                    candidate.length < (intentTarget?.length ?: 0)))
                        if (better) {
                            intentBest = score
                            intentTarget = candidate
                        }
                    }
                }
            } else {
                intentBest = maxCosine(embed(text), vectors)
            }
            if (intentBest > bestScore) {
                secondScore = bestScore
                bestScore = intentBest
                bestIntent = intent
                bestTarget = intentTarget
            } else if (intentBest > secondScore) {
                secondScore = intentBest
            }
        }

        val looksLikeQuestion = rawText.contains('?') ||
            rawText.contains('؟') || tokens.size > 5
        val slotIntent = bestIntent == SemanticIntent.OPEN_APP ||
            bestIntent == SemanticIntent.TAP ||
            bestIntent == SemanticIntent.DESTRUCTIVE
        val unsure = bestScore <
            (if (slotIntent) MIN_SLOT_CONFIDENCE else MIN_CONFIDENCE) ||
            (bestScore - secondScore < MIN_MARGIN && bestScore < 0.55f)
        return when {
            bestIntent == SemanticIntent.QUESTION ->
                SemanticResult(SemanticIntent.QUESTION, null, bestScore, false)
            bestIntent == SemanticIntent.SCREEN_QUESTION && !unsure ->
                SemanticResult(SemanticIntent.SCREEN_QUESTION, null, bestScore, false)
            unsure && looksLikeQuestion ->
                SemanticResult(SemanticIntent.QUESTION, null, bestScore, false)
            unsure ->
                SemanticResult(bestIntent, bestTarget, bestScore, true)
            else ->
                SemanticResult(bestIntent, bestTarget, bestScore, false)
        }
    }

    private fun maxCosine(vector: FloatArray, candidates: List<FloatArray>): Float =
        candidates.maxOfOrNull { cosine(vector, it) } ?: 0f

    private fun cosine(a: FloatArray, b: FloatArray): Float {
        var dot = 0f
        for (i in a.indices) dot += a[i] * b[i]
        return dot // both L2-normalised
    }

    private fun normalize(text: String): String =
        text.lowercase()
            .replace(Regex("[^\\p{L}\\p{N} ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun embed(text: String): FloatArray {
        val vector = FloatArray(DIMENSIONS)
        val normalized = normalize(text)
        if (normalized.isBlank()) return vector
        val tokens = normalized.split(' ').filter { it.isNotBlank() }
        tokens.forEach { addFeature(vector, "w:$it", 2.0f) }
        for (i in 0 until tokens.size - 1) {
            addFeature(vector, "b:${tokens[i]} ${tokens[i + 1]}", 1.5f)
        }
        val padded = "  $normalized  "
        for (n in 3..5) {
            for (i in 0..padded.length - n) {
                addFeature(vector, "c:${padded.substring(i, i + n)}", 0.5f)
            }
        }
        var norm = 0.0
        for (value in vector) norm += value.toDouble() * value
        norm = sqrt(norm)
        if (norm > 0) {
            for (i in vector.indices) vector[i] = (vector[i] / norm).toFloat()
        }
        return vector
    }

    private fun addFeature(vector: FloatArray, feature: String, weight: Float) {
        var hash = -3750763034362895579L // FNV-1a 64 offset basis
        for (ch in feature) {
            hash = hash xor ch.code.toLong()
            hash *= 1099511628211L
        }
        val index = ((hash % DIMENSIONS) + DIMENSIONS) % DIMENSIONS
        val sign = if (hash and 0x100000000L != 0L) -1f else 1f
        vector[index.toInt()] += sign * weight
    }
}
