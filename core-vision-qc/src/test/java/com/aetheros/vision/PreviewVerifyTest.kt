package com.aetheros.vision

import com.aetheros.common.Bounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewVerifyTest {

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    /** Flat screen with one solid button: preview should be exact. */
    private fun flatScreen(): IntArray {
        val w = 160
        val h = 320
        val pixels = IntArray(w * h) { argb(16, 20, 26) }
        for (y in 240 until 280) {
            for (x in 40 until 120) pixels[y * w + x] = argb(0, 194, 168)
        }
        return pixels
    }

    /** Fine checkerboard detail the coarse mosaic cannot preview. */
    private fun detailedScreen(): IntArray {
        val w = 160
        val h = 320
        val pixels = IntArray(w * h) { argb(16, 20, 26) }
        for (y in 40 until 200) {
            for (x in 20 until 140) {
                val cell = (x / 4 + y / 4) % 2
                pixels[y * w + x] =
                    if (cell == 0) argb(240, 240, 240) else argb(10, 10, 10)
            }
        }
        return pixels
    }

    @Test
    fun identicalFlatPreviewDiffNearZero() {
        val pixels = flatScreen()
        val frame = PixelPacket.encode(160, 320, pixels)
        val diff = PreviewVerify.diff(frame, pixels)
        assertTrue("diff ${diff.meanAbsDiff}", diff.meanAbsDiff < 2f)
        assertTrue(diff.matches)
    }

    @Test
    fun refineOnFlatScreenNeedsNoRounds() {
        val pixels = flatScreen()
        val refined = PreviewVerify.refine(160, 320, pixels)
        assertEquals(0, refined.rounds)
        assertTrue(refined.diff.matches)
        assertEquals(1, refined.diffHistory.size)
    }

    @Test
    fun refinementDecreasesDiffOnDetailedScreen() {
        val pixels = detailedScreen()
        val refined = PreviewVerify.refine(
            160, 320, pixels, maxRounds = 2,
        )
        assertTrue(
            "history ${refined.diffHistory}",
            refined.diffHistory.size >= 2,
        )
        assertTrue(
            "diff must decrease: ${refined.diffHistory}",
            refined.diffHistory.last() < refined.diffHistory.first(),
        )
        assertTrue(refined.rounds >= 1)
    }

    @Test
    fun worstCellsPointAtDetailedArea() {
        val pixels = detailedScreen()
        val frame = PixelPacket.encode(160, 320, pixels)
        val diff = PreviewVerify.diff(frame, pixels)
        assertTrue(diff.worstCells.isNotEmpty())
        val worst = diff.worstCells.first()
        // Detailed area is y 40..200; worst cell must overlap it.
        assertTrue(
            "worst cell ${worst.first} diff ${worst.second}",
            worst.first.bottom > 40 && worst.first.top < 200 &&
                worst.second > diff.meanAbsDiff,
        )
    }

    @Test
    fun elementBoxesExcludedFromDiff() {
        val pixels = flatScreen()
        val elements = listOf(
            EyeElement(
                "Send", Bounds(40, 240, 120, 280),
                EyeSource.TREE, 1.0f, true,
            ),
        )
        val frame = PixelPacket.encode(160, 320, pixels, elements = elements)
        val withBoxes = PreviewVerify.renderPreviewWithBoxes(frame, elements)
        // Boxes are drawn in the preview image itself...
        assertTrue(withBoxes.any { it == 0xFF00C2A8.toInt() })
        // ...but excluded from the diff, so the flat screen still matches.
        val diff = PreviewVerify.diff(frame, pixels, elements)
        assertTrue("diff ${diff.meanAbsDiff}", diff.matches)
    }
}
