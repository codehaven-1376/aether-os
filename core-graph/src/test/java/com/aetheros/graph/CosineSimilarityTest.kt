package com.aetheros.graph

import org.junit.Assert.assertEquals
import org.junit.Test

class CosineSimilarityTest {

    @Test
    fun `identical vectors have similarity one`() {
        val v = floatArrayOf(1f, 2f, 3f)
        assertEquals(1f, CosineSimilarity.cosine(v, v), 1e-6f)
    }

    @Test
    fun `scaled vector has similarity one`() {
        val a = floatArrayOf(1f, 2f, 3f)
        val b = floatArrayOf(2f, 4f, 6f)
        assertEquals(1f, CosineSimilarity.cosine(a, b), 1e-6f)
    }

    @Test
    fun `orthogonal vectors have similarity zero`() {
        val a = floatArrayOf(1f, 0f)
        val b = floatArrayOf(0f, 1f)
        assertEquals(0f, CosineSimilarity.cosine(a, b), 1e-6f)
    }

    @Test
    fun `opposite vectors have similarity minus one`() {
        val a = floatArrayOf(1f, 1f)
        val b = floatArrayOf(-1f, -1f)
        assertEquals(-1f, CosineSimilarity.cosine(a, b), 1e-6f)
    }

    @Test
    fun `zero vector has similarity zero`() {
        val zero = floatArrayOf(0f, 0f, 0f)
        val v = floatArrayOf(1f, 2f, 3f)
        assertEquals(0f, CosineSimilarity.cosine(zero, v), 1e-6f)
        assertEquals(0f, CosineSimilarity.cosine(v, zero), 1e-6f)
        assertEquals(0f, CosineSimilarity.cosine(zero, zero), 1e-6f)
    }

    @Test
    fun `empty and mismatched vectors have similarity zero`() {
        assertEquals(0f, CosineSimilarity.cosine(floatArrayOf(), floatArrayOf()), 1e-6f)
        assertEquals(
            0f,
            CosineSimilarity.cosine(floatArrayOf(1f, 2f), floatArrayOf(1f)),
            1e-6f,
        )
    }
}
