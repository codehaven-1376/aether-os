package com.aetheros.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageQualityTest {

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    private fun checkerboard(size: Int): IntArray =
        IntArray(size * size) { i ->
            val x = i % size
            val y = i / size
            if ((x + y) % 2 == 0) argb(0, 0, 0) else argb(255, 255, 255)
        }

    /** Smooth horizontal gradient: the synthetic stand-in for a blurred image. */
    private fun blurredGradient(size: Int): IntArray =
        IntArray(size * size) { i ->
            val x = i % size
            val v = 100 + x / 4
            argb(v, v, v)
        }

    @Test
    fun `sharp image has higher sharpness than blurred image`() {
        val sharp = ImageQuality.analyze(checkerboard(64), 64, 64)
        val blurred = ImageQuality.analyze(blurredGradient(64), 64, 64)
        assertTrue(
            "sharp=${sharp.sharpness} blurred=${blurred.sharpness}",
            sharp.sharpness > blurred.sharpness,
        )
        assertTrue(blurred.sharpness < 1.0)
    }

    @Test
    fun `brightness reflects mean luminance`() {
        val white = ImageQuality.analyze(IntArray(16 * 16) { argb(255, 255, 255) }, 16, 16)
        val black = ImageQuality.analyze(IntArray(16 * 16) { argb(0, 0, 0) }, 16, 16)
        val gray = ImageQuality.analyze(IntArray(16 * 16) { argb(128, 128, 128) }, 16, 16)

        assertEquals(255.0, white.brightness, 0.01)
        assertEquals(0.0, black.brightness, 0.01)
        assertEquals(128.0, gray.brightness, 0.01)
        assertEquals(0.0, gray.contrast, 0.01)
        assertEquals(0.0, gray.sharpness, 0.01)
    }

    @Test
    fun `colorful image scores higher colorfulness than gray`() {
        val colorful = ImageQuality.analyze(
            IntArray(16 * 16) { i -> if (i % 2 == 0) argb(255, 0, 0) else argb(0, 0, 255) },
            16, 16,
        )
        val gray = ImageQuality.analyze(IntArray(16 * 16) { argb(128, 128, 128) }, 16, 16)
        assertTrue(colorful.colorfulness > gray.colorfulness)
        assertEquals(0.0, gray.colorfulness, 0.01)
    }

    @Test
    fun `aesthetic score stays within 0 to 100`() {
        val images = listOf(
            ImageQuality.analyze(checkerboard(64), 64, 64),
            ImageQuality.analyze(blurredGradient(64), 64, 64),
            ImageQuality.analyze(IntArray(16 * 16) { argb(0, 0, 0) }, 16, 16),
            ImageQuality.analyze(IntArray(16 * 16) { argb(255, 255, 255) }, 16, 16),
        )
        for (metrics in images) {
            val score = ImageQuality.aestheticScore(metrics)
            assertTrue("score=$score", score in 0.0..100.0)
        }
    }

    @Test
    fun `metrics report original dimensions`() {
        val metrics = ImageQuality.analyze(IntArray(10 * 6) { argb(10, 20, 30) }, 10, 6)
        assertEquals(10, metrics.width)
        assertEquals(6, metrics.height)
    }
}
