package com.aetheros.vision

import kotlin.math.sqrt

/** Result of resolving a spoken description to one element. */
data class GroundingResult(
    val element: EyeElement?,
    val score: Float,
    /** True when meaning was too unclear to tap; ask, never guess. */
    val needsClarification: Boolean,
    /** Best few candidates, for a clarification question. */
    val candidates: List<EyeElement>,
)

/**
 * L5 grounding: a spoken description ("ammi wali chat", "settings wala
 * button", "the blue send icon" text part) resolved to the best
 * [EyeElement] by semantic similarity — the same hashed word/bigram/
 * char-ngram embedding approach as the intent classifier, self-contained
 * here. Exact/contained text scores highest; below [MIN_SCORE], or when
 * the top two are too close, it asks instead of guessing a tap.
 * Pure Kotlin, unit-tested.
 */
object EyeGrounding {

    const val MIN_SCORE = 0.45f
    const val MIN_MARGIN = 0.05f
    private const val DIMENSIONS = 512

    fun resolve(description: String, elements: List<EyeElement>): GroundingResult {
        val query = normalize(description)
        if (query.isBlank() || elements.isEmpty()) {
            return GroundingResult(null, 0f, true, emptyList())
        }
        val queryVector = embed(query)
        val scored = elements
            .map { element -> element to score(query, queryVector, element) }
            .sortedByDescending { it.second }
        val (best, bestScore) = scored.first()
        val secondScore = scored.getOrNull(1)?.second ?: 0f
        val unsure = bestScore < MIN_SCORE ||
            (bestScore - secondScore < MIN_MARGIN && bestScore < 0.8f)
        return GroundingResult(
            element = if (unsure) null else best,
            score = bestScore,
            needsClarification = unsure,
            candidates = scored.take(3).map { it.first },
        )
    }

    private fun score(query: String, queryVector: FloatArray, element: EyeElement): Float {
        val label = normalize(element.text)
        if (label.isBlank()) return 0f
        val containment = when {
            label == query -> 1.0f
            label.contains(query) || query.contains(label) -> 0.95f
            else -> 0f
        }
        val semantic = cosine(queryVector, embed(label))
        // Tree elements are exact; OCR carries recognizer confidence.
        return maxOf(containment, semantic) * (0.7f + 0.3f * element.confidence)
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

    private fun cosine(a: FloatArray, b: FloatArray): Float {
        var dot = 0f
        for (i in a.indices) dot += a[i] * b[i]
        return dot // both L2-normalised
    }
}
