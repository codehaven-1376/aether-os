package com.aetheros.vision

import com.aetheros.common.Bounds
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Preview-exact verification: the machine format must prove its
 * preview IS the screen before the AI trusts it.
 *
 * Owner order: process screen elements/logos as machine formats
 * "that's preview exact screen so be human eyes type for ai". A human
 * eye checks its own perception against reality continuously. Here:
 * render the packet preview (tile mosaic + element boxes), diff it
 * against the actual screenshot pixels, and where the preview does
 * not match the screen, zoom deeper there and re-encode — once or
 * twice — until the preview matches within threshold, or honestly
 * report that it does not. Coordinates inside a verified preview are
 * evidence; coordinates inside an unverified one are a guess, and the
 * pre-tap eye check treats them that way.
 *
 * Pure functions over IntArray ARGB, unit-tested on synthetic frames.
 */
object PreviewVerify {

    /** Mean-abs-diff (per channel, 0..255) at/below which the
     *  preview is accepted as matching the screen. */
    const val DEFAULT_THRESHOLD = 12f

    data class PreviewDiff(
        /** Mean absolute per-channel error, 0..255. */
        val meanAbsDiff: Float,
        /** Worst grid cells (bounds + their mean diff), worst first. */
        val worstCells: List<Pair<Bounds, Float>>,
        /** True when meanAbsDiff <= threshold used. */
        val matches: Boolean,
    )

    data class RefinedPacket(
        val frame: PixelFrame,
        val diff: PreviewDiff,
        /** Refinement rounds actually run (0 = first packet matched). */
        val rounds: Int,
        /** Diff history, first packet first: proof it converged. */
        val diffHistory: List<Float>,
    )

    /**
     * Preview image of a packet: tile mosaic with element boxes drawn
     * as 2px outlines — what the AI effectively "sees" of the screen.
     */
    fun renderPreviewWithBoxes(
        frame: PixelFrame,
        elements: List<EyeElement> = emptyList(),
    ): IntArray {
        val out = PixelPacket.renderPreview(frame)
        for (element in elements) {
            if (!element.bounds.isValid) continue
            drawBox(out, frame.width, frame.height, element.bounds)
        }
        return out
    }

    /**
     * Diff a packet preview against the actual pixels. The mosaic is
     * compared pixel-for-pixel; element-box outlines are excluded
     * (they are annotation, not screen content). Per-cell diffs use
     * the packet's 8x16 base grid so worst cells map straight back to
     * tiles that need deeper zoom.
     */
    fun diff(
        frame: PixelFrame,
        pixels: IntArray,
        elements: List<EyeElement> = emptyList(),
        threshold: Float = DEFAULT_THRESHOLD,
    ): PreviewDiff {
        val preview = PixelPacket.renderPreview(frame)
        val width = frame.width
        val height = frame.height
        val cellDiff = FloatArray(PixelPacket.GRID_COLS * PixelPacket.GRID_ROWS)
        val cellCount = IntArray(cellDiff.size)
        var sum = 0L
        var count = 0L
        for (y in 0 until height) {
            val row = y * width
            val cellRow = min(
                y * PixelPacket.GRID_ROWS / max(height, 1),
                PixelPacket.GRID_ROWS - 1,
            )
            for (x in 0 until width) {
                if (onBoxOutline(x, y, elements)) continue
                val a = preview[row + x]
                val b = pixels[row + x]
                val d = abs(red(a) - red(b)) + abs(green(a) - green(b)) +
                    abs(blue(a) - blue(b))
                sum += d
                count++
                val cellCol = min(
                    x * PixelPacket.GRID_COLS / max(width, 1),
                    PixelPacket.GRID_COLS - 1,
                )
                val cell = cellRow * PixelPacket.GRID_COLS + cellCol
                cellDiff[cell] += d / 3f
                cellCount[cell]++
            }
        }
        val mean = if (count == 0L) 0f else sum.toFloat() / (count * 3f)
        val worst = cellDiff.indices
            .filter { cellCount[it] > 0 }
            .map { cell ->
                val col = cell % PixelPacket.GRID_COLS
                val row = cell / PixelPacket.GRID_COLS
                val bounds = Bounds(
                    col * width / PixelPacket.GRID_COLS,
                    row * height / PixelPacket.GRID_ROWS,
                    (col + 1) * width / PixelPacket.GRID_COLS,
                    (row + 1) * height / PixelPacket.GRID_ROWS,
                )
                bounds to cellDiff[cell] / cellCount[cell]
            }
            .sortedByDescending { it.second }
            .take(8)
        return PreviewDiff(mean, worst, mean <= threshold)
    }

    /**
     * Encode, verify the preview against the screen, and refine with
     * deeper zoom + a larger tile budget while the diff is above
     * [threshold], up to [maxRounds] refinements. Returns the best
     * packet with its diff history; [PreviewDiff.matches] is honest —
     * a screen the format cannot preview exactly says so instead of
     * pretending.
     */
    fun refine(
        width: Int,
        height: Int,
        pixels: IntArray,
        elements: List<EyeElement> = emptyList(),
        previous: PixelFrame? = null,
        threshold: Float = DEFAULT_THRESHOLD,
        maxRounds: Int = 2,
        timestampMs: Long = 0L,
    ): RefinedPacket {
        var maxTiles = PixelPacket.MAX_TILES
        var maxZoom = PixelPacket.MAX_ZOOM_LEVEL
        var frame = PixelPacket.encode(
            width, height, pixels, previous, elements, timestampMs,
            maxTiles = maxTiles, maxZoomLevel = maxZoom,
        )
        var currentDiff = diff(frame, pixels, elements, threshold)
        val history = mutableListOf(currentDiff.meanAbsDiff)
        var rounds = 0
        while (!currentDiff.matches && rounds < maxRounds) {
            // Zoom deeper where the preview disagrees with reality:
            // a bigger tile budget + one more zoom level lets salient
            // (high-diff) tiles subdivide further.
            maxTiles *= 2
            maxZoom += 1
            val refined = PixelPacket.encode(
                width, height, pixels, previous, elements, timestampMs,
                maxTiles = maxTiles, maxZoomLevel = maxZoom,
            )
            val refinedDiff = diff(refined, pixels, elements, threshold)
            rounds++
            history.add(refinedDiff.meanAbsDiff)
            if (refinedDiff.meanAbsDiff <= currentDiff.meanAbsDiff) {
                frame = refined
                currentDiff = refinedDiff
            } else {
                // Refinement stopped helping; keep the better packet
                // and report honestly.
                break
            }
        }
        return RefinedPacket(frame, currentDiff, rounds, history)
    }

    // -- helpers ----------------------------------------------------------

    private const val BOX_COLOR = 0xFF00C2A8.toInt()

    private fun drawBox(out: IntArray, width: Int, height: Int, b: Bounds) {
        val left = b.left.coerceIn(0, width - 1)
        val right = (b.right - 1).coerceIn(0, width - 1)
        val top = b.top.coerceIn(0, height - 1)
        val bottom = (b.bottom - 1).coerceIn(0, height - 1)
        for (x in left..right) {
            out[top * width + x] = BOX_COLOR
            if (top + 1 < height) out[(top + 1) * width + x] = BOX_COLOR
            out[bottom * width + x] = BOX_COLOR
            if (bottom - 1 >= 0) out[(bottom - 1) * width + x] = BOX_COLOR
        }
        for (y in top..bottom) {
            out[y * width + left] = BOX_COLOR
            if (left + 1 < width) out[y * width + left + 1] = BOX_COLOR
            out[y * width + right] = BOX_COLOR
            if (right - 1 >= 0) out[y * width + right - 1] = BOX_COLOR
        }
    }

    private fun onBoxOutline(x: Int, y: Int, elements: List<EyeElement>): Boolean {
        if (elements.isEmpty()) return false
        for (element in elements) {
            val b = element.bounds
            if (!b.isValid) continue
            val nearVertical = (x in b.left..b.left + 1 ||
                x in b.right - 2 until b.right) && y in b.top until b.bottom
            val nearHorizontal = (y in b.top..b.top + 1 ||
                y in b.bottom - 2 until b.bottom) && x in b.left until b.right
            if (nearVertical || nearHorizontal) return true
        }
        return false
    }

    private fun red(p: Int): Int = (p shr 16) and 0xFF
    private fun green(p: Int): Int = (p shr 8) and 0xFF
    private fun blue(p: Int): Int = p and 0xFF
}
