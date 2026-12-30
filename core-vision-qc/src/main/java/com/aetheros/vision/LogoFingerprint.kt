package com.aetheros.vision

import com.aetheros.common.Bounds
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Logo/icon machine format: an element recognised by what it LOOKS
 * like, not by where coordinates claim it sits.
 *
 * Owner order: "we can't trust on coordinates but if we process
 * screen elements logos as machine formats that's preview exact
 * screen so be human eyes type for ai." A human eye does not remember
 * pixel coordinates of the WhatsApp logo; it remembers the green
 * rounded square with the white phone glyph, and finds it wherever it
 * moved. [LogoFingerprint] is that memory as data:
 *
 *  - dHash: 8x8 luminance-gradient bits (shape, position/scale free)
 *  - colour grid: 4x4 mean-colour cells (where the colours sit —
 *    this is what stops a different logo, or a sub-crop of the right
 *    one, from matching)
 *  - colour signature: top colours + coverage (the green of the logo)
 *  - edge signature: 4x4 grid of edge density (glyph strokes where)
 *  - aspect + source size (scale search anchor)
 *
 * Compact bytes ([encode]/[decode], <100 B) so fingerprints can live
 * in graph memory beside learned screens. [locate] searches a frame
 * at multiple scales and returns where the logo actually is now —
 * the fix for disturbed coordinates: re-find by appearance, tap the
 * corrected bounds.
 *
 * Pure Kotlin over IntArray ARGB, sampling-bounded (a candidate costs
 * a fixed small sample grid whatever its pixel size). UI logos/icons
 * only: no face recognition or identification anywhere.
 */
data class LogoFingerprint(
    /** 64-bit difference hash of luminance gradients. */
    val dHash: Long,
    /** 4x4 mean-colour grid, row-major ARGB. */
    val colorGrid: List<Int>,
    /** Top colours (ARGB) with coverage per-mille, largest first. */
    val colors: List<PaletteEntry>,
    /** 4x4 edge-density grid, row-major, each 0..255. */
    val edgeGrid: List<Int>,
    /** width*1000/height of the source crop. */
    val aspectPermille: Int,
    val sourceWidth: Int,
    val sourceHeight: Int,
)

/** A logo found in a frame by appearance. */
data class LocatedLogo(
    val bounds: Bounds,
    /** 0..1 appearance match score. */
    val score: Float,
)

object LogoFingerprints {

    /** Score at/above which appearance is accepted as the same logo. */
    const val MATCH_THRESHOLD = 0.78f

    private const val MAX_COLORS = 4
    private const val SAMPLE_GRID = 32

    /**
     * Fingerprint of the [bounds] region of a frame (whole frame when
     * bounds is null). Sampling-bounded: reads at most a
     * [SAMPLE_GRID]x[SAMPLE_GRID] grid plus hash probes.
     */
    fun fingerprint(
        pixels: IntArray,
        width: Int,
        height: Int,
        bounds: Bounds? = null,
    ): LogoFingerprint {
        val region = clamp(bounds ?: Bounds(0, 0, width, height), width, height)
        require(region.width > 0 && region.height > 0) { "empty region" }

        fun lumAt(fx: Float, fy: Float): Float {
            val x = (region.left + fx * (region.width - 1))
                .roundToInt().coerceIn(region.left, region.right - 1)
            val y = (region.top + fy * (region.height - 1))
                .roundToInt().coerceIn(region.top, region.bottom - 1)
            val p = pixels[y * width + x]
            return 0.299f * red(p) + 0.587f * green(p) + 0.114f * blue(p)
        }

        // dHash: horizontal gradient sign on a 9x8 probe grid.
        var dHash = 0L
        for (row in 0 until 8) {
            var prev = lumAt(0f, row / 7f)
            for (col in 1..8) {
                val cur = lumAt(col / 8f, row / 7f)
                dHash = (dHash shl 1) or if (cur > prev) 1L else 0L
                prev = cur
            }
        }
        // Colour signature + edge grid from one bounded sample pass.
        val bins = HashMap<Int, Int>()
        val binSums = HashMap<Int, LongArray>()
        val edgeSums = FloatArray(16)
        val edgeCounts = IntArray(16)
        val gridSums = Array(16) { LongArray(3) }
        val gridCounts = IntArray(16)
        var samples = 0
        for (gy in 0 until SAMPLE_GRID) {
            val fy = (gy + 0.5f) / SAMPLE_GRID
            val y = (region.top + fy * (region.height - 1))
                .roundToInt().coerceIn(region.top, region.bottom - 1)
            for (gx in 0 until SAMPLE_GRID) {
                val fx = (gx + 0.5f) / SAMPLE_GRID
                val x = (region.left + fx * (region.width - 1))
                    .roundToInt().coerceIn(region.left, region.right - 1)
                val p = pixels[y * width + x]
                val key = ((red(p) shr 5) shl 6) or
                    ((green(p) shr 5) shl 3) or (blue(p) shr 5)
                bins[key] = (bins[key] ?: 0) + 1
                val sums = binSums.getOrPut(key) { LongArray(3) }
                sums[0] += red(p); sums[1] += green(p); sums[2] += blue(p)
                samples++
                // Edge: luminance step to the right neighbour sample.
                val rightX = min(x + max(1, region.width / SAMPLE_GRID), width - 1)
                val q = pixels[y * width + rightX]
                val step = abs(
                    (0.299f * red(p) + 0.587f * green(p) + 0.114f * blue(p)) -
                        (0.299f * red(q) + 0.587f * green(q) + 0.114f * blue(q)),
                ) / 255f
                val cell = (gy * 4 / SAMPLE_GRID) * 4 + (gx * 4 / SAMPLE_GRID)
                edgeSums[cell] += step
                edgeCounts[cell]++
                gridSums[cell][0] += red(p)
                gridSums[cell][1] += green(p)
                gridSums[cell][2] += blue(p)
                gridCounts[cell]++
            }
        }
        val colors = bins.entries
            .sortedWith(
                compareByDescending<Map.Entry<Int, Int>> { it.value }
                    .thenBy { it.key },
            )
            .take(MAX_COLORS)
            .map { (key, count) ->
                val sums = binSums.getValue(key)
                PaletteEntry(
                    argb = argb(
                        (sums[0] / count).toInt(),
                        (sums[1] / count).toInt(),
                        (sums[2] / count).toInt(),
                    ),
                    coveragePermille = (count * 1000f / samples).roundToInt(),
                )
            }
        val edgeGrid = (0 until 16).map { cell ->
            val density = if (edgeCounts[cell] == 0) {
                0f
            } else {
                edgeSums[cell] / edgeCounts[cell]
            }
            (density * 255f).roundToInt().coerceIn(0, 255)
        }
        val colorGrid = (0 until 16).map { cell ->
            val count = max(gridCounts[cell], 1)
            argb(
                (gridSums[cell][0] / count).toInt(),
                (gridSums[cell][1] / count).toInt(),
                (gridSums[cell][2] / count).toInt(),
            )
        }
        return LogoFingerprint(
            dHash = dHash,
            colorGrid = colorGrid,
            colors = colors,
            edgeGrid = edgeGrid,
            aspectPermille = region.width * 1000 / region.height,
            sourceWidth = region.width,
            sourceHeight = region.height,
        )
    }

    /**
     * Appearance match 0..1. Shape hashes dominate, colour and edge
     * layout confirm; aspect mismatch penalises. Same logo shifted or
     * scaled scores high (hashes are position/scale free); a different
     * logo scores low even at the same coordinates.
     */
    fun matchScore(a: LogoFingerprint, b: LogoFingerprint): Float {
        val dSim = 1f - java.lang.Long.bitCount(a.dHash xor b.dHash) / 64f
        var gridSim = 0f
        for (i in 0 until 16) {
            val sim = (1f - colorDistance(
                a.colorGrid.getOrElse(i) { 0 },
                b.colorGrid.getOrElse(i) { 0 },
            ) / MAX_COLOR_DISTANCE).coerceIn(0f, 1f)
            gridSim += sim * sim
        }
        gridSim /= 16f
        val colorSim = colorSimilarity(a.colors, b.colors)
        var edgeDiff = 0f
        for (i in 0 until 16) {
            edgeDiff += abs(
                a.edgeGrid.getOrElse(i) { 0 } - b.edgeGrid.getOrElse(i) { 0 },
            ) / 255f
        }
        val edgeSim = 1f - edgeDiff / 16f
        val aspectSim = 1f - min(
            1f,
            abs(a.aspectPermille - b.aspectPermille).toFloat() /
                max(a.aspectPermille, b.aspectPermille).coerceAtLeast(1),
        )
        return (0.25f * dSim + 0.35f * gridSim + 0.15f * colorSim +
            0.15f * edgeSim + 0.10f * aspectSim).coerceIn(0f, 1f)
    }

    /** Convenience: fingerprint [candidate] region and score vs [expected]. */
    fun matchAt(
        expected: LogoFingerprint,
        pixels: IntArray,
        width: Int,
        height: Int,
        bounds: Bounds,
    ): Float = matchScore(
        expected, fingerprint(pixels, width, height, bounds),
    )

    /**
     * Multi-scale template locate: search the frame for [expected] by
     * appearance at 0.5x..2x its source size and return the best
     * bounds + score, or null when nothing reaches [minScore]. This
     * is how disturbed coordinates get fixed instead of obeyed: the
     * logo is re-found where it actually is.
     */
    fun locate(
        expected: LogoFingerprint,
        pixels: IntArray,
        width: Int,
        height: Int,
        minScore: Float = MATCH_THRESHOLD,
    ): LocatedLogo? {
        // Coarse best per scale, then 1px refinement of each: a
        // sub-crop at the wrong scale can outscore the true bounds on
        // the coarse grid, but never after refinement.
        var best: LocatedLogo? = null
        for (scale in SCALES) {
            val w = (expected.sourceWidth * scale).roundToInt()
            val h = (expected.sourceHeight * scale).roundToInt()
            if (w < 8 || h < 8 || w > width || h > height) continue
            val strideX = max(2, w / 4)
            val strideY = max(2, h / 4)
            var coarse: LocatedLogo? = null
            var top = 0
            while (top + h <= height) {
                var left = 0
                while (left + w <= width) {
                    val bounds = Bounds(left, top, left + w, top + h)
                    val score = matchAt(expected, pixels, width, height, bounds)
                    if (coarse == null || score > coarse.score) {
                        coarse = LocatedLogo(bounds, score)
                    }
                    left += strideX
                }
                top += strideY
            }
            val seed = coarse ?: continue
            var refined = seed
            for (rTop in (seed.bounds.top - strideY)..(seed.bounds.top + strideY)) {
                if (rTop < 0 || rTop + h > height) continue
                for (rLeft in (seed.bounds.left - strideX)..(seed.bounds.left + strideX)) {
                    if (rLeft < 0 || rLeft + w > width) continue
                    val bounds = Bounds(rLeft, rTop, rLeft + w, rTop + h)
                    val score = matchAt(expected, pixels, width, height, bounds)
                    if (score > refined.score) {
                        refined = LocatedLogo(bounds, score)
                    }
                }
            }
            if (refined.score >= minScore &&
                (best == null || refined.score > best.score)
            ) {
                best = refined
            }
        }
        return best
    }

    // -- compact bytes ----------------------------------------------------

    /**
     * Encode to compact bytes (<100 B): hashes, aspect, source size,
     * colour signature, edge grid. For graph-memory storage.
     */
    fun encode(fp: LogoFingerprint): ByteArray {
        val out = ArrayList<Byte>(96)
        fun putLong(v: Long) {
            for (shift in 56 downTo 0 step 8) out.add((v shr shift).toByte())
        }
        fun putShort(v: Int) {
            out.add((v shr 8).toByte()); out.add(v.toByte())
        }
        putLong(fp.dHash)
        for (cell in fp.colorGrid) {
            out.add(red(cell).toByte())
            out.add(green(cell).toByte())
            out.add(blue(cell).toByte())
        }
        putShort(fp.aspectPermille)
        putShort(fp.sourceWidth)
        putShort(fp.sourceHeight)
        out.add(fp.colors.size.toByte())
        for (color in fp.colors) {
            out.add(red(color.argb).toByte())
            out.add(green(color.argb).toByte())
            out.add(blue(color.argb).toByte())
            putShort(color.coveragePermille)
        }
        for (cell in fp.edgeGrid) out.add(cell.toByte())
        return ByteArray(out.size) { out[it] }
    }

    /** Inverse of [encode]; null on malformed input, never throws. */
    fun decode(bytes: ByteArray): LogoFingerprint? {
        return try {
            var pos = 0
            fun getLong(): Long {
                var v = 0L
                repeat(8) { v = (v shl 8) or (bytes[pos++].toLong() and 0xFF) }
                return v
            }
            fun getShort(): Int =
                ((bytes[pos++].toInt() and 0xFF) shl 8) or
                    (bytes[pos++].toInt() and 0xFF)
            val dHash = getLong()
            val colorGrid = (0 until 16).map {
                val r = bytes[pos++].toInt() and 0xFF
                val g = bytes[pos++].toInt() and 0xFF
                val b = bytes[pos++].toInt() and 0xFF
                argb(r, g, b)
            }
            val aspect = getShort()
            val sourceWidth = getShort()
            val sourceHeight = getShort()
            val colorCount = bytes[pos++].toInt() and 0xFF
            if (colorCount > MAX_COLORS) return null
            val colors = (0 until colorCount).map {
                val r = bytes[pos++].toInt() and 0xFF
                val g = bytes[pos++].toInt() and 0xFF
                val b = bytes[pos++].toInt() and 0xFF
                PaletteEntry(argb(r, g, b), getShort())
            }
            val edgeGrid = (0 until 16).map { bytes[pos++].toInt() and 0xFF }
            if (pos != bytes.size) return null
            LogoFingerprint(
                dHash, colorGrid, colors, edgeGrid, aspect,
                sourceWidth, sourceHeight,
            )
        } catch (e: Exception) {
            null
        }
    }

    // -- helpers ----------------------------------------------------------

    private val SCALES = floatArrayOf(0.5f, 0.75f, 1f, 1.5f, 2f)

    private fun clamp(bounds: Bounds, width: Int, height: Int): Bounds =
        Bounds(
            bounds.left.coerceIn(0, width),
            bounds.top.coerceIn(0, height),
            bounds.right.coerceIn(0, width),
            bounds.bottom.coerceIn(0, height),
        )

    /** Coverage-weighted nearest-colour similarity 0..1. */
    private fun colorSimilarity(
        a: List<PaletteEntry>,
        b: List<PaletteEntry>,
    ): Float {
        if (a.isEmpty() || b.isEmpty()) return 0f
        fun directed(from: List<PaletteEntry>, to: List<PaletteEntry>): Float {
            var total = 0f
            var weight = 0f
            for (entry in from) {
                val nearest = to.minOf { colorDistance(entry.argb, it.argb) }
                val sim = (1f - nearest / MAX_COLOR_DISTANCE).coerceIn(0f, 1f)
                total += sim * entry.coveragePermille
                weight += entry.coveragePermille
            }
            return if (weight == 0f) 0f else total / weight
        }
        return (directed(a, b) + directed(b, a)) / 2f
    }

    private const val MAX_COLOR_DISTANCE = 441.7f // sqrt(3)*255

    private fun colorDistance(a: Int, b: Int): Float {
        val dr = (red(a) - red(b)).toFloat()
        val dg = (green(a) - green(b)).toFloat()
        val db = (blue(a) - blue(b)).toFloat()
        return sqrt(dr * dr + dg * dg + db * db)
    }

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or
            (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)

    private fun red(p: Int): Int = (p shr 16) and 0xFF
    private fun green(p: Int): Int = (p shr 8) and 0xFF
    private fun blue(p: Int): Int = p and 0xFF
}
