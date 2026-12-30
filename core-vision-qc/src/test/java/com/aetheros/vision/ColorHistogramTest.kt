package com.aetheros.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorHistogramTest {

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    @Test
    fun `histogram sums to one`() {
        val pixels = IntArray(64 * 64) { i ->
            val v = (i * 7) % 256
            argb(v, v, v)
        }
        val histogram = ColorHistogram.histogram(pixels)
        assertEquals(16, histogram.size)
        assertEquals(1.0, histogram.sum(), 1e-9)
    }

    @Test
    fun `histogram respects bin count and sums to one`() {
        val pixels = IntArray(100) { i -> argb(i * 2, i * 2, i * 2) }
        val histogram = ColorHistogram.histogram(pixels, bins = 8)
        assertEquals(8, histogram.size)
        assertEquals(1.0, histogram.sum(), 1e-9)
    }

    @Test
    fun `black and white land in opposite bins`() {
        val black = ColorHistogram.histogram(IntArray(100) { argb(0, 0, 0) })
        val white = ColorHistogram.histogram(IntArray(100) { argb(255, 255, 255) })
        assertEquals(1.0, black.first(), 1e-9)
        assertEquals(1.0, white.last(), 1e-9)
    }

    @Test
    fun `distance is zero for identical and positive for different`() {
        val black = ColorHistogram.histogram(IntArray(100) { argb(0, 0, 0) })
        val white = ColorHistogram.histogram(IntArray(100) { argb(255, 255, 255) })

        assertEquals(0.0, ColorHistogram.histogramDistance(black, black), 1e-9)
        assertTrue(ColorHistogram.histogramDistance(black, white) > 0.0)
        // Disjoint normalised histograms: chi-square distance is exactly 2.
        assertEquals(2.0, ColorHistogram.histogramDistance(black, white), 1e-9)
    }

    @Test
    fun `empty pixels give zero histogram`() {
        val histogram = ColorHistogram.histogram(IntArray(0))
        assertEquals(0.0, histogram.sum(), 1e-9)
    }
}
