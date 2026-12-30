package com.aetheros.graph

import kotlin.math.sqrt

/**
 * Cosine similarity between embedding vectors, used to match a described
 * screen/element against stored embeddings.
 */
object CosineSimilarity {

    /**
     * Returns similarity in [-1, 1]: 1 for identical direction, 0 for
     * orthogonal vectors. Returns 0 when either vector is empty, the
     * dimensions differ, or either vector has zero magnitude (no meaningful
     * direction to compare).
     */
    fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.isEmpty() || a.size != b.size) return 0f

        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in a.indices) {
            val x = a[i].toDouble()
            val y = b[i].toDouble()
            dot += x * y
            normA += x * x
            normB += y * y
        }
        if (normA == 0.0 || normB == 0.0) return 0f

        return (dot / (sqrt(normA) * sqrt(normB))).toFloat().coerceIn(-1f, 1f)
    }
}
