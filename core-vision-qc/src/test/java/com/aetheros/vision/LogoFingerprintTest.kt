package com.aetheros.vision

import com.aetheros.common.Bounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class LogoFingerprintTest {

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    /**
     * Draw a logo in normalized space: green rounded-square body,
     * white circle, dark glyph bars. [variant] 1 = different logo
     * (red body, horizontal white bars) for mismatch tests.
     */
    private fun drawLogo(
        pixels: IntArray,
        width: Int,
        left: Int,
        top: Int,
        size: Int,
        variant: Int = 0,
    ) {
        for (y in 0 until size) {
            for (x in 0 until size) {
                val fx = x.toFloat() / size
                val fy = y.toFloat() / size
                val color = if (variant == 0) {
                    val dx = fx - 0.5f
                    val dy = fy - 0.5f
                    when {
                        dx * dx + dy * dy < 0.09f &&
                            fx in 0.42f..0.58f && fy in 0.35f..0.65f ->
                            argb(10, 60, 40)
                        dx * dx + dy * dy < 0.12f -> argb(245, 245, 245)
                        else -> argb(20, 180, 90)
                    }
                } else {
                    when {
                        fy in 0.25f..0.40f || fy in 0.60f..0.75f ->
                            argb(245, 245, 245)
                        else -> argb(200, 40, 40)
                    }
                }
                pixels[(top + y) * width + (left + x)] = color
            }
        }
    }

    private fun frameWithLogo(
        logoLeft: Int,
        logoTop: Int,
        logoSize: Int,
        variant: Int = 0,
    ): IntArray {
        val w = 320
        val h = 480
        val pixels = IntArray(w * h) { argb(16, 20, 26) }
        drawLogo(pixels, w, logoLeft, logoTop, logoSize, variant)
        return pixels
    }

    private fun reference(): LogoFingerprint {
        val pixels = frameWithLogo(0, 0, 48)
        return LogoFingerprints.fingerprint(
            pixels, 320, 480, Bounds(0, 0, 48, 48),
        )
    }

    @Test
    fun sameLogoShiftedMatchesHigh() {
        val ref = reference()
        val shifted = frameWithLogo(200, 300, 48)
        val score = LogoFingerprints.matchAt(
            ref, shifted, 320, 480, Bounds(200, 300, 248, 348),
        )
        assertTrue("shifted score $score", score >= 0.95f)
    }

    @Test
    fun sameLogoScaledMatchesHigh() {
        val ref = reference()
        val scaled = frameWithLogo(100, 100, 72)
        val score = LogoFingerprints.matchAt(
            ref, scaled, 320, 480, Bounds(100, 100, 172, 172),
        )
        assertTrue(
            "scaled score $score",
            score >= LogoFingerprints.MATCH_THRESHOLD,
        )
    }

    @Test
    fun differentLogoAtSameCoordinatesMatchesLow() {
        val ref = reference()
        val other = frameWithLogo(200, 300, 48, variant = 1)
        val score = LogoFingerprints.matchAt(
            ref, other, 320, 480, Bounds(200, 300, 248, 348),
        )
        assertTrue(
            "different logo score $score",
            score < LogoFingerprints.MATCH_THRESHOLD,
        )
    }

    @Test
    fun locateFindsPlantedLogoByAppearance() {
        val ref = reference()
        val frame = frameWithLogo(200, 300, 48)
        val located = LogoFingerprints.locate(ref, frame, 320, 480)
        assertNotNull(located)
        val b = located!!.bounds
        assertTrue("left ${b.left}", abs(b.left - 200) <= 4)
        assertTrue("top ${b.top}", abs(b.top - 300) <= 4)
        assertTrue("score ${located.score}", located.score >= 0.9f)
    }

    @Test
    fun locateFindsScaledLogo() {
        val ref = reference()
        val frame = frameWithLogo(120, 260, 72)
        val located = LogoFingerprints.locate(ref, frame, 320, 480)
        assertNotNull(located)
        val b = located!!.bounds
        assertTrue("left ${b.left}", abs(b.left - 120) <= 8)
        assertTrue("top ${b.top}", abs(b.top - 260) <= 8)
    }

    @Test
    fun locateReturnsNullWhenLogoAbsent() {
        val ref = reference()
        val frame = frameWithLogo(200, 300, 48, variant = 1)
        assertNull(LogoFingerprints.locate(ref, frame, 320, 480))
    }

    @Test
    fun encodeDecodeRoundTrip() {
        val ref = reference()
        val bytes = LogoFingerprints.encode(ref)
        assertTrue("bytes ${bytes.size}", bytes.size < 100)
        val decoded = LogoFingerprints.decode(bytes)
        assertEquals(ref, decoded)
        assertNull(LogoFingerprints.decode(byteArrayOf(1, 2, 3)))
    }
}
