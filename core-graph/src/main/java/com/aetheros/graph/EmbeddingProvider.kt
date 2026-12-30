package com.aetheros.graph

/**
 * Produces a dense embedding vector for [text] (a screen description,
 * element label, or user goal), or null when no embedding is available.
 *
 * Interface only for now: the production implementation will run a
 * MiniLM sentence-embedding model via ONNX Runtime on-device. Until that
 * lands, [NoOpEmbeddingProvider] is used and callers must treat a null
 * embedding as "semantic matching unavailable" and fall back to exact
 * hash / graph navigation.
 */
interface EmbeddingProvider {
    suspend fun embed(text: String): FloatArray?
}

/**
 * Placeholder provider used until the MiniLM ONNX model is integrated.
 * Always returns null; never throws.
 */
class NoOpEmbeddingProvider : EmbeddingProvider {
    override suspend fun embed(text: String): FloatArray? = null
}
