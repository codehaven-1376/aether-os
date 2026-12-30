package com.aetheros.vision

import com.aetheros.common.Bounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import com.aetheros.common.WorkerMesh
import kotlinx.coroutines.runBlocking
import org.junit.Test

class PixelPacketTest {

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    /**
     * Synthetic screen 160x320: flat dark background, a solid teal
     * button rectangle, and text-like white bars in one detailed area.
     */
    private fun synthetic(): IntArray {
        val w = 160
        val h = 320
        val pixels = IntArray(w * h) { argb(16, 20, 26) }
        fun rect(left: Int, top: Int, right: Int, bottom: Int, color: Int) {
            for (y in top until bottom) {
                for (x in left until right) pixels[y * w + x] = color
            }
        }
        // Button: aligned to the 8x16 grid (cells are 20x20).
        rect(40, 240, 120, 280, argb(0, 194, 168))
        // Text-like bars: detailed checker detail inside cells x 20..60.
        for (row in 0 until 6) {
            val top = 42 + row * 10
            var x = 22
            while (x < 58) {
                rect(x, top, minOf(x + 6, 58), top + 4, argb(240, 240, 240))
                x += 10
            }
        }
        return pixels
    }

    @Test
    fun regionsFoundNearExpectedBoundsWithMergedText() {
        val elements = listOf(
            EyeElement(
                "Send", Bounds(40, 240, 120, 280), EyeSource.TREE, 1.0f, true,
            ),
        )
        val frame = PixelPacket.encode(160, 320, synthetic(), elements = elements)
        val button = frame.regions.firstOrNull { it.text?.contains("Send") == true }
        assertTrue("button region with merged text", button != null)
        val b = button!!.bounds
        assertTrue(b.left <= 40 && b.right >= 120)
        assertTrue(b.top <= 240 && b.bottom >= 280)
        assertTrue(frame.regions.size <= PixelPacket.MAX_REGIONS)
    }

    @Test
    fun salientTilesZoomDeeperThanFlatAndCapHolds() {
        val frame = PixelPacket.encode(160, 320, synthetic())
        assertTrue(frame.tiles.size <= PixelPacket.MAX_TILES)
        // Detailed text-bar area (x 20..60, y 40..100) zooms past level 1.
        val detailedZoom = frame.tiles.any {
            it.level >= 2 && it.bounds.left < 60 && it.bounds.right > 20 &&
                it.bounds.top < 100 && it.bounds.bottom > 40
        }
        assertTrue("detailed area zooms", detailedZoom)
        // Flat bottom-left corner never subdivides.
        val flatZoom = frame.tiles.any {
            it.level >= 2 && it.bounds.right <= 20 && it.bounds.top >= 300
        }
        assertTrue("flat area stays coarse", !flatZoom)
    }

    @Test
    fun paletteCoverageSumsToWhole() {
        val frame = PixelPacket.encode(160, 320, synthetic())
        assertTrue(frame.palette.isNotEmpty())
        assertTrue(frame.palette.size <= PixelPacket.MAX_PALETTE)
        val coverage = frame.palette.sumOf { it.coveragePermille }
        assertTrue("coverage ~1000 permille, was $coverage", coverage in 980..1020)
        // Dominant colour is the dark background.
        val top = frame.palette.first()
        assertTrue(top.coveragePermille > 500)
    }

    @Test
    fun deltaMarksOnlyChangedTiles() {
        val before = PixelPacket.encode(160, 320, synthetic())
        val changedPixels = synthetic()
        // Small change: one cell turns red.
        for (y in 300 until 320) {
            for (x in 140 until 160) changedPixels[y * 160 + x] = argb(255, 40, 40)
        }
        val after = PixelPacket.encode(160, 320, changedPixels, previous = before)
        assertTrue(after.changedTiles.isNotEmpty())
        assertTrue(
            "only a few tiles changed: ${after.changedTiles.size}",
            after.changedTiles.size < after.tiles.size / 4,
        )
        assertTrue(
            after.changedTiles.all {
                it.bounds.right > 120 && it.bounds.bottom > 280
            },
        )
        // Unchanged frame vs itself: nothing changed (video delta = empty).
        val same = PixelPacket.encode(160, 320, synthetic(), previous = before)
        assertEquals(0, same.changedTiles.size)
    }

    @Test
    fun previewReconstructsActualImageWithinBoundedError() {
        val pixels = synthetic()
        val frame = PixelPacket.encode(160, 320, pixels)
        val preview = PixelPacket.renderPreview(frame)
        assertEquals(160 * 320, preview.size)
        val error = PixelPacket.meanAbsError(pixels, preview)
        assertTrue("preview mean error bounded, was $error", error < 18f)
        // Preview keeps the button teal and background dark.
        val buttonPixel = preview[260 * 160 + 80]
        assertTrue(((buttonPixel shr 8) and 0xFF) > 120)
        val bgPixel = preview[310 * 160 + 10]
        assertTrue(((bgPixel shr 16) and 0xFF) < 60)
    }

    @Test
    fun renderTextCappedAndFarSmallerThanScreenshot() {
        // Busy noisy screen: worst case for packet growth.
        val w = 360
        val h = 720
        var seed = 123456789
        fun next(): Int {
            seed = seed * 1103515245 + 12345
            return (seed ushr 16) and 0xFF
        }
        val pixels = IntArray(w * h) { argb(next(), next(), next()) }
        val frame = PixelPacket.encode(w, h, pixels)
        val text = PixelPacket.renderText(frame)
        assertTrue(text.length <= PixelPacket.MAX_RENDER_CHARS)
        val screenshotBytes = ScenePacket.screenshotRawBytes(768, 1536)
        assertTrue(
            "packet text ${text.length} << screenshot $screenshotBytes",
            text.length * 50 < screenshotBytes,
        )
        assertTrue(frame.tiles.size <= PixelPacket.MAX_TILES)
        assertTrue(frame.regions.size <= PixelPacket.MAX_REGIONS)
    }

    @Test
    fun cropBoundsAreSmallSalientAndNeverFullFrame() {
        val frame = PixelPacket.encode(160, 320, synthetic())
        val crops = PixelPacket.cropBounds(frame)
        assertTrue(crops.isNotEmpty())
        assertTrue(crops.size <= 3)
        assertTrue(
            crops.none { it.width >= frame.width && it.height >= frame.height },
        )
    }

    @Test
    fun parallelEncodingMatchesSequentialExactly() = runBlocking {
        val mesh = WorkerMesh(parallelism = 4, queueCapacityPerLane = 256)
        try {
            val elements = listOf(
                EyeElement(
                    "Send", Bounds(40, 240, 120, 280),
                    EyeSource.TREE, 1.0f, true,
                ),
            )
            val sequential = PixelPacket.encode(
                160, 320, synthetic(), elements = elements,
            )
            val parallel = PixelPacket.encodeParallel(
                160, 320, synthetic(), elements = elements, mesh = mesh,
            )
            // Deterministic merge: identical packet regardless of
            // worker completion order.
            assertEquals(sequential.palette, parallel.palette)
            assertEquals(sequential.tiles, parallel.tiles)
            assertEquals(sequential.regions, parallel.regions)
            assertEquals(
                PixelPacket.renderText(sequential),
                PixelPacket.renderText(parallel),
            )
        } finally {
            mesh.close()
        }
    }

    @Test
    fun encodingIsDeterministic() {
        val a = PixelPacket.encode(160, 320, synthetic())
        val b = PixelPacket.encode(160, 320, synthetic())
        assertEquals(PixelPacket.renderText(a), PixelPacket.renderText(b))
        assertEquals(a.tiles.size, b.tiles.size)
        assertEquals(a.palette, b.palette)
    }
}
