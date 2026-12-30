package com.aetheros.vision

import com.aetheros.common.AetherWorkers
import com.aetheros.common.Bounds
import com.aetheros.common.Lane
import com.aetheros.common.WorkerMesh
import kotlinx.coroutines.runBlocking
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Tier-2 pixel machine format: the eye watches every pixel, but the AI
 * never receives the exact image.
 *
 * Owner order: do not give the model exact images. Instead the eye
 * scans all pixels, zooms where detail lives, and emits a machine
 * format whose preview is the actual image — palette + tile mosaic
 * reconstructs a recognisable preview ([PixelPacket.renderPreview]),
 * regions carry bounds/colour/edge/text, and a video is just a stream
 * of delta packets (only changed tiles/regions per frame).
 *
 * Layers inside one packet:
 *  - Palette: <=16 colours (histogram-seeded k-means-lite) + coverage.
 *  - Zoom pyramid: 8x16 tile grid with per-tile mean colour, luminance
 *    variance, Sobel-lite edge density, palette index. Salient tiles
 *    (high edge/variance, or changed vs the previous frame) subdivide
 *    2x2 recursively — the eye zooms where detail is; flat regions
 *    stay coarse. Total tiles capped.
 *  - Regions: connected components over the salient-tile mask, merged
 *    with OCR/tree element bounds + contained text when available.
 *  - Temporal delta: changed tiles/regions vs the previous packet.
 *
 * [PixelPacket.renderText] is the model input: a few KB of terse lines
 * instead of a screenshot's image tokens. Only when that verdict is
 * still unsure does the judge send small zoom crops (<=256px, max 3)
 * of the most salient regions — never the full exact image.
 *
 * Pure Kotlin over IntArray ARGB pixels: unit-testable without Android
 * Bitmap. Screen analysis only: no face recognition/identification.
 */

data class PaletteEntry(
    /** ARGB colour. */
    val argb: Int,
    /** Share of sampled pixels, per-mille (sums to ~1000). */
    val coveragePermille: Int,
)

data class PixelTile(
    val id: Int,
    /** 1 = base 8x16 grid, 2/3 = zoom subdivisions. */
    val level: Int,
    val bounds: Bounds,
    /** Mean ARGB colour of the tile. */
    val meanColor: Int,
    /** Luminance variance (0 = perfectly flat). */
    val variance: Float,
    /** Mean Sobel edge magnitude, 0..1. */
    val edgeDensity: Float,
    val paletteIndex: Int,
    val salient: Boolean,
    val changed: Boolean,
) {
    /** Ranking score for zoom/crop priority. */
    val salience: Float get() = edgeDensity + min(variance / 4000f, 0.5f) +
        if (changed) 0.25f else 0f
}

data class PixelRegion(
    val id: Int,
    val bounds: Bounds,
    val meanColor: Int,
    val edgeDensity: Float,
    /** OCR/tree text contained in this region, if any. */
    val text: String?,
    val changed: Boolean,
)

data class PixelFrame(
    val width: Int,
    val height: Int,
    val timestampMs: Long,
    val palette: List<PaletteEntry>,
    val tiles: List<PixelTile>,
    val regions: List<PixelRegion>,
) {
    val changedTiles: List<PixelTile> get() = tiles.filter { it.changed }
    val changedRegions: List<PixelRegion> get() = regions.filter { it.changed }
    val salientTiles: List<PixelTile> get() = tiles.filter { it.salient }
}

object PixelPacket {

    const val GRID_COLS = 8
    const val GRID_ROWS = 16
    const val MAX_TILES = 256
    const val MAX_REGIONS = 32
    const val MAX_PALETTE = 16
    const val MAX_ZOOM_LEVEL = 3
    const val MAX_RENDER_CHARS = 4000

    private const val SALIENT_EDGE = 0.06f
    private const val SALIENT_VARIANCE = 600f
    private const val CHANGED_COLOR_DISTANCE = 28f
    private const val CHANGED_EDGE_DELTA = 0.05f

    /**
     * Watch every pixel of [pixels] (ARGB, row-major, [width]x[height])
     * and build the machine packet. [previous] enables changed marking
     * (video = stream of these deltas). [elements] are OCR/tree elements
     * whose text/bounds merge into regions when available.
     */
    fun encode(
        width: Int,
        height: Int,
        pixels: IntArray,
        previous: PixelFrame? = null,
        elements: List<EyeElement> = emptyList(),
        timestampMs: Long = 0L,
        maxTiles: Int = MAX_TILES,
        maxZoomLevel: Int = MAX_ZOOM_LEVEL,
    ): PixelFrame = runBlocking {
        encodeInternal(
            width, height, pixels, previous, elements, timestampMs,
            maxTiles, maxZoomLevel,
        ) { eye, boundsList ->
            boundsList.map { eye.stats(it) }
        }
    }

    /**
     * Same packet, tile/region analysis fanned out over the worker
     * mesh (thousands of queued virtual workers, bounded threads).
     * Stats are pure reads over shared luminance/edge arrays and the
     * merge is index-ordered, so the result is identical to [encode]
     * regardless of worker completion order — asserted in tests.
     * This is the crore-byte path: a 4K frame's tile stats parallelise
     * instead of serialising on the caller's thread.
     */
    suspend fun encodeParallel(
        width: Int,
        height: Int,
        pixels: IntArray,
        previous: PixelFrame? = null,
        elements: List<EyeElement> = emptyList(),
        timestampMs: Long = 0L,
        mesh: WorkerMesh = AetherWorkers.mesh,
        lane: Lane = Lane.HIGH,
        maxTiles: Int = MAX_TILES,
        maxZoomLevel: Int = MAX_ZOOM_LEVEL,
    ): PixelFrame = encodeInternal(
        width, height, pixels, previous, elements, timestampMs,
        maxTiles, maxZoomLevel,
    ) { eye, boundsList ->
        mesh.mapParallel(boundsList, lane) { eye.stats(it) }
    }

    private suspend fun encodeInternal(
        width: Int,
        height: Int,
        pixels: IntArray,
        previous: PixelFrame?,
        elements: List<EyeElement>,
        timestampMs: Long,
        maxTiles: Int,
        maxZoomLevel: Int,
        statsBatch: suspend (Eye, List<Bounds>) -> List<Eye.Stats>,
    ): PixelFrame {
        require(width > 0 && height > 0) { "empty image" }
        require(pixels.size >= width * height) { "pixel buffer too small" }
        val eye = Eye(width, height, pixels)
        val palette = eye.palette()
        val prevByBounds = previous?.tiles
            ?.associateBy { boundsKey(it.bounds) }
            .orEmpty()

        fun makeTile(
            id: Int,
            level: Int,
            bounds: Bounds,
            stats: Eye.Stats,
        ): PixelTile {
            val prev = prevByBounds[boundsKey(bounds)]
            val changed = previous != null && (prev == null ||
                colorDistance(stats.meanColor, prev.meanColor) >
                CHANGED_COLOR_DISTANCE ||
                abs(stats.edgeDensity - prev.edgeDensity) >
                CHANGED_EDGE_DELTA)
            val salient = stats.edgeDensity >= SALIENT_EDGE ||
                stats.variance >= SALIENT_VARIANCE || changed
            return PixelTile(
                id = id,
                level = level,
                bounds = bounds,
                meanColor = stats.meanColor,
                variance = stats.variance,
                edgeDensity = stats.edgeDensity,
                paletteIndex = nearestPalette(palette, stats.meanColor),
                salient = salient,
                changed = changed,
            )
        }

        // Base grid, then zoom: subdivide salient tiles 2x2, deepest
        // detail first, until the tile cap. Flat areas stay coarse.
        val tiles = ArrayList<PixelTile>()
        var nextId = 0
        val baseBounds = ArrayList<Bounds>(GRID_COLS * GRID_ROWS)
        for (row in 0 until GRID_ROWS) {
            for (col in 0 until GRID_COLS) {
                baseBounds.add(cellBounds(width, height, col, row))
            }
        }
        val baseStats = statsBatch(eye, baseBounds)
        val baseTiles = baseBounds.mapIndexed { index, bounds ->
            makeTile(nextId++, 1, bounds, baseStats[index])
        }
        tiles.addAll(baseTiles)
        var frontier = baseTiles.filter { it.salient }
            .sortedByDescending { it.salience }
        var level = 1
        while (level < maxZoomLevel && frontier.isNotEmpty()) {
            val childBounds = ArrayList<Bounds>()
            for (parent in frontier) {
                if (tiles.size + childBounds.size + 4 > maxTiles) break
                childBounds.addAll(quadrants(parent.bounds))
            }
            if (childBounds.isEmpty()) break
            val childStats = statsBatch(eye, childBounds)
            val children = childBounds.mapIndexed { index, bounds ->
                makeTile(nextId++, level + 1, bounds, childStats[index])
            }
            tiles.addAll(children)
            frontier = children.filter { it.salient }
                .sortedByDescending { it.salience }
            level++
        }

        val regions = buildRegions(eye, baseTiles, elements, previous, statsBatch)
        return PixelFrame(width, height, timestampMs, palette, tiles, regions)
    }

    /**
     * Terse machine text for the model: header, palette, regions,
     * salient tiles, changed ids. Capped at [MAX_RENDER_CHARS]; the
     * full exact image is never rendered or sent.
     */
    fun renderText(frame: PixelFrame, maxChars: Int = MAX_RENDER_CHARS): String {
        val sb = StringBuilder()
        sb.append("PX|").append(frame.width).append('x').append(frame.height)
            .append("|pal=").append(frame.palette.size)
            .append("|tiles=").append(frame.tiles.size)
            .append("|regions=").append(frame.regions.size).append('\n')
        frame.palette.forEachIndexed { index, entry ->
            sb.append("P").append(index).append('|')
                .append(hex(entry.argb)).append('|')
                .append(entry.coveragePermille).append('\n')
        }
        for (region in frame.regions) {
            sb.append("R").append(region.id).append('|')
                .append(perMilleBounds(region.bounds, frame.width, frame.height))
                .append('|').append(hex(region.meanColor))
                .append('|').append((region.edgeDensity * 1000).roundToInt())
            if (region.changed) sb.append("|chg")
            region.text?.takeIf { it.isNotBlank() }?.let {
                sb.append('|').append(it.replace('|', ' ').replace('\n', ' ').take(48))
            }
            sb.append('\n')
            if (sb.length > maxChars) return sb.substring(0, maxChars)
        }
        val salient = frame.salientTiles
            .sortedByDescending { it.salience }
            .take(48)
        for (tile in salient) {
            sb.append("T").append(tile.level).append('|')
                .append(perMilleBounds(tile.bounds, frame.width, frame.height))
                .append("|p").append(tile.paletteIndex)
                .append('|').append((tile.edgeDensity * 1000).roundToInt())
                .append('|').append(tile.variance.roundToInt())
            if (tile.changed) sb.append("|chg")
            sb.append('\n')
            if (sb.length > maxChars) return sb.substring(0, maxChars)
        }
        val changed = frame.changedTiles.map { it.id }
        if (changed.isNotEmpty()) {
            sb.append("CHG|").append(changed.take(64).joinToString(",")).append('\n')
        }
        return if (sb.length > maxChars) sb.substring(0, maxChars) else sb.toString()
    }

    /**
     * Preview reconstruction: palette/tile-mean mosaic at tile
     * resolution, deeper zoom tiles painted over coarse ones. The
     * preview is recognisably the actual image, proving the format
     * carries the visuals — as data, not as the exact image.
     */
    fun renderPreview(frame: PixelFrame): IntArray {
        val out = IntArray(frame.width * frame.height)
        val background = frame.palette.firstOrNull()?.argb ?: 0xFF000000.toInt()
        out.fill(background)
        for (tile in frame.tiles.sortedBy { it.level }) {
            val b = tile.bounds
            val left = b.left.coerceIn(0, frame.width)
            val right = b.right.coerceIn(0, frame.width)
            val top = b.top.coerceIn(0, frame.height)
            val bottom = b.bottom.coerceIn(0, frame.height)
            for (y in top until bottom) {
                val rowStart = y * frame.width
                for (x in left until right) {
                    out[rowStart + x] = tile.meanColor
                }
            }
        }
        return out
    }

    /**
     * Bounds worth a zoom crop when the packet verdict is still
     * unsure: most salient regions first, then salient zoom tiles,
     * overlaps merged. At most [max] crops; the caller scales each to
     * <=256px. Never the full frame.
     */
    fun cropBounds(frame: PixelFrame, max: Int = 3): List<Bounds> {
        val candidates = ArrayList<Bounds>()
        frame.regions
            .sortedByDescending { it.edgeDensity + if (it.changed) 0.25f else 0f }
            .forEach { candidates.add(it.bounds) }
        frame.salientTiles
            .sortedByDescending { it.salience }
            .forEach { candidates.add(it.bounds) }
        val picked = ArrayList<Bounds>()
        for (candidate in candidates) {
            if (picked.size >= max) break
            if (!candidate.isValid) continue
            if (candidate.width >= frame.width && candidate.height >= frame.height) {
                continue // never the full exact image
            }
            if (picked.any { iou(it, candidate) > 0.5f }) continue
            picked.add(candidate)
        }
        return picked
    }

    /** Mean absolute per-channel error between two same-size images. */
    fun meanAbsError(a: IntArray, b: IntArray): Float {
        val n = min(a.size, b.size)
        if (n == 0) return 0f
        var sum = 0L
        for (i in 0 until n) {
            sum += abs(red(a[i]) - red(b[i])) +
                abs(green(a[i]) - green(b[i])) +
                abs(blue(a[i]) - blue(b[i]))
        }
        return sum.toFloat() / (n * 3f)
    }

    // -- regions ----------------------------------------------------------

    private data class RegionDraft(
        var bounds: Bounds,
        val texts: MutableList<String>,
    )

    private suspend fun buildRegions(
        eye: Eye,
        baseTiles: List<PixelTile>,
        elements: List<EyeElement>,
        previous: PixelFrame?,
        statsBatch: suspend (Eye, List<Bounds>) -> List<Eye.Stats>,
    ): List<PixelRegion> {
        // Connected components over the salient base-tile mask.
        val mask = BooleanArray(GRID_COLS * GRID_ROWS)
        baseTiles.forEachIndexed { index, tile -> mask[index] = tile.salient }
        val seen = BooleanArray(mask.size)
        val boxes = ArrayList<Bounds>()
        for (start in mask.indices) {
            if (!mask[start] || seen[start]) continue
            val queue = ArrayDeque<Int>()
            queue.addLast(start)
            seen[start] = true
            var left = Int.MAX_VALUE
            var top = Int.MAX_VALUE
            var right = Int.MIN_VALUE
            var bottom = Int.MIN_VALUE
            while (queue.isNotEmpty()) {
                val index = queue.removeFirst()
                val b = baseTiles[index].bounds
                left = min(left, b.left); top = min(top, b.top)
                right = max(right, b.right); bottom = max(bottom, b.bottom)
                val col = index % GRID_COLS
                val row = index / GRID_COLS
                val neighbours = listOf(
                    if (col > 0) index - 1 else -1,
                    if (col < GRID_COLS - 1) index + 1 else -1,
                    if (row > 0) index - GRID_COLS else -1,
                    if (row < GRID_ROWS - 1) index + GRID_COLS else -1,
                )
                for (next in neighbours) {
                    if (next >= 0 && mask[next] && !seen[next]) {
                        seen[next] = true
                        queue.addLast(next)
                    }
                }
            }
            boxes.add(Bounds(left, top, right, bottom))
        }

        // Merge OCR/tree elements: attach text to the overlapping
        // region (union bounds), else the element becomes a region.
        val drafts = boxes.map { RegionDraft(it, mutableListOf()) }.toMutableList()
        val useful = elements
            .filter { it.bounds.isValid && (it.text.isNotBlank() || it.clickable) }
            .sortedWith(compareByDescending<EyeElement> { it.clickable }
                .thenByDescending { it.confidence })
        for (element in useful) {
            val host = drafts.firstOrNull { draft ->
                iou(draft.bounds, element.bounds) > 0f ||
                    (element.bounds.centerX in draft.bounds.left until draft.bounds.right &&
                        element.bounds.centerY in draft.bounds.top until draft.bounds.bottom)
            }
            if (host != null) {
                host.bounds = union(host.bounds, element.bounds)
                if (element.text.isNotBlank() && element.text !in host.texts) {
                    host.texts.add(element.text)
                }
            } else if (drafts.size < MAX_REGIONS) {
                drafts.add(
                    RegionDraft(
                        element.bounds,
                        if (element.text.isBlank()) mutableListOf()
                        else mutableListOf(element.text),
                    ),
                )
            }
        }

        val prevRegions = previous?.regions.orEmpty()
        val kept = drafts
            .sortedWith(compareBy<RegionDraft> { it.bounds.top }.thenBy { it.bounds.left })
            .take(MAX_REGIONS)
        val regionStats = statsBatch(eye, kept.map { it.bounds })
        return kept
            .mapIndexed { id, draft ->
                val stats = regionStats[id]
                val text = draft.texts.joinToString(" ").takeIf { it.isNotBlank() }
                val match = prevRegions.maxByOrNull { iou(it.bounds, draft.bounds) }
                val changed = previous != null && (match == null ||
                    iou(match.bounds, draft.bounds) < 0.5f ||
                    colorDistance(stats.meanColor, match.meanColor) >
                    CHANGED_COLOR_DISTANCE || match.text != text)
                PixelRegion(
                    id = id,
                    bounds = draft.bounds,
                    meanColor = stats.meanColor,
                    edgeDensity = stats.edgeDensity,
                    text = text,
                    changed = changed,
                )
            }
    }

    // -- pixel eye ----------------------------------------------------------

    private class Eye(
        val width: Int,
        val height: Int,
        private val pixels: IntArray,
    ) {
        private val luminance = FloatArray(width * height)
        private val edge = FloatArray(width * height)

        init {
            for (i in 0 until width * height) {
                val p = pixels[i]
                luminance[i] = 0.299f * red(p) + 0.587f * green(p) +
                    0.114f * blue(p)
            }
            // Sobel-lite: central differences, normalised to 0..1.
            for (y in 0 until height) {
                val yUp = max(y - 1, 0) * width
                val yDown = min(y + 1, height - 1) * width
                val yRow = y * width
                for (x in 0 until width) {
                    val xLeft = max(x - 1, 0)
                    val xRight = min(x + 1, width - 1)
                    val gx = luminance[yRow + xRight] - luminance[yRow + xLeft]
                    val gy = luminance[yDown + x] - luminance[yUp + x]
                    edge[yRow + x] =
                        (sqrt(gx * gx + gy * gy) / (2f * 255f)).coerceIn(0f, 1f)
                }
            }
        }

        data class Stats(
            val meanColor: Int,
            val variance: Float,
            val edgeDensity: Float,
        )

        fun stats(bounds: Bounds): Stats {
            val left = bounds.left.coerceIn(0, width)
            val right = bounds.right.coerceIn(0, width)
            val top = bounds.top.coerceIn(0, height)
            val bottom = bounds.bottom.coerceIn(0, height)
            if (right <= left || bottom <= top) {
                return Stats(0xFF000000.toInt(), 0f, 0f)
            }
            var rSum = 0L; var gSum = 0L; var bSum = 0L
            var lumSum = 0.0; var lumSqSum = 0.0; var edgeSum = 0.0
            var count = 0L
            for (y in top until bottom) {
                val row = y * width
                for (x in left until right) {
                    val p = pixels[row + x]
                    rSum += red(p); gSum += green(p); bSum += blue(p)
                    val lum = luminance[row + x].toDouble()
                    lumSum += lum; lumSqSum += lum * lum
                    edgeSum += edge[row + x]
                    count++
                }
            }
            val meanLum = lumSum / count
            val variance = (lumSqSum / count - meanLum * meanLum)
                .coerceAtLeast(0.0).toFloat()
            val meanColor = argb(
                (rSum / count).toInt(),
                (gSum / count).toInt(),
                (bSum / count).toInt(),
            )
            return Stats(meanColor, variance, (edgeSum / count).toFloat())
        }

        /** Histogram-seeded k-means-lite palette, <=16 colours. */
        fun palette(): List<PaletteEntry> {
            val total = width * height
            val step = max(1, total / 20000)
            val samples = ArrayList<Int>()
            var i = 0
            while (i < total) {
                samples.add(pixels[i])
                i += step
            }
            if (samples.isEmpty()) return emptyList()
            // Seed centres from the most common 4-bit-quantised bins.
            val bins = HashMap<Int, Int>()
            for (p in samples) {
                val key = ((red(p) shr 4) shl 8) or
                    ((green(p) shr 4) shl 4) or (blue(p) shr 4)
                bins[key] = (bins[key] ?: 0) + 1
            }
            var centres = bins.entries
                .sortedWith(compareByDescending<Map.Entry<Int, Int>> { it.value }
                    .thenBy { it.key })
                .take(MAX_PALETTE)
                .map { entry ->
                    val key = entry.key
                    argb(
                        ((key shr 8) and 0xF) * 17,
                        ((key shr 4) and 0xF) * 17,
                        (key and 0xF) * 17,
                    )
                }
                .toMutableList()
            if (centres.isEmpty()) centres.add(samples.first())
            var counts = IntArray(centres.size)
            repeat(4) {
                val rSums = LongArray(centres.size)
                val gSums = LongArray(centres.size)
                val bSums = LongArray(centres.size)
                counts = IntArray(centres.size)
                for (p in samples) {
                    var best = 0
                    var bestDist = Float.MAX_VALUE
                    centres.forEachIndexed { index, centre ->
                        val d = colorDistance(p, centre)
                        if (d < bestDist) { bestDist = d; best = index }
                    }
                    counts[best]++
                    rSums[best] += red(p)
                    gSums[best] += green(p)
                    bSums[best] += blue(p)
                }
                centres = centres.mapIndexed { index, centre ->
                    if (counts[index] == 0) centre else argb(
                        (rSums[index] / counts[index]).toInt(),
                        (gSums[index] / counts[index]).toInt(),
                        (bSums[index] / counts[index]).toInt(),
                    )
                }.toMutableList()
            }
            return centres.indices
                .filter { counts[it] > 0 }
                .map { index ->
                    PaletteEntry(
                        argb = centres[index],
                        coveragePermille =
                            (counts[index] * 1000f / samples.size).roundToInt(),
                    )
                }
                .sortedByDescending { it.coveragePermille }
        }
    }

    // -- helpers ------------------------------------------------------------

    private fun cellBounds(width: Int, height: Int, col: Int, row: Int): Bounds {
        val left = col * width / GRID_COLS
        val right = (col + 1) * width / GRID_COLS
        val top = row * height / GRID_ROWS
        val bottom = (row + 1) * height / GRID_ROWS
        return Bounds(left, top, max(right, left + 1), max(bottom, top + 1))
    }

    private fun quadrants(bounds: Bounds): List<Bounds> {
        val midX = (bounds.left + bounds.right) / 2
        val midY = (bounds.top + bounds.bottom) / 2
        if (midX <= bounds.left || midY <= bounds.top ||
            midX >= bounds.right || midY >= bounds.bottom
        ) {
            return listOf(bounds)
        }
        return listOf(
            Bounds(bounds.left, bounds.top, midX, midY),
            Bounds(midX, bounds.top, bounds.right, midY),
            Bounds(bounds.left, midY, midX, bounds.bottom),
            Bounds(midX, midY, bounds.right, bounds.bottom),
        )
    }

    private fun union(a: Bounds, b: Bounds): Bounds = Bounds(
        min(a.left, b.left), min(a.top, b.top),
        max(a.right, b.right), max(a.bottom, b.bottom),
    )

    private fun boundsKey(bounds: Bounds): Long =
        (bounds.left.toLong() shl 48) or (bounds.top.toLong() shl 32) or
            (bounds.right.toLong() shl 16) or bounds.bottom.toLong()

    private fun nearestPalette(palette: List<PaletteEntry>, color: Int): Int {
        if (palette.isEmpty()) return 0
        var best = 0
        var bestDist = Float.MAX_VALUE
        palette.forEachIndexed { index, entry ->
            val d = colorDistance(color, entry.argb)
            if (d < bestDist) { bestDist = d; best = index }
        }
        return best
    }

    private fun perMilleBounds(bounds: Bounds, width: Int, height: Int): String {
        fun pm(value: Int, total: Int) =
            (value.toFloat() * 1000f / max(total, 1)).roundToInt().coerceIn(0, 1000)
        return "${pm(bounds.left, width)},${pm(bounds.top, height)}," +
            "${pm(bounds.width, width)},${pm(bounds.height, height)}"
    }

    private fun hex(argb: Int): String =
        "#%02X%02X%02X".format(red(argb), green(argb), blue(argb))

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
