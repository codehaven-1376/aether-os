package com.aetheros.vision

import com.aetheros.common.Bounds
import com.aetheros.common.Lane
import com.aetheros.common.WorkerMesh
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import java.util.PriorityQueue
import kotlin.math.sqrt

/** One indexed position. [bounds] are per-mille screen coordinates. */
data class IndexedPosition<T>(
    val id: Long,
    val bounds: Bounds,
    val value: T,
)

/**
 * Uniform-grid spatial index over per-mille space (0..1000 x 0..1000).
 *
 * This is the lacs-of-positions path: 100,000 elements must not mean
 * 100,000 comparisons per question. Each position is registered in
 * every grid cell its bounds overlap; point/rect queries touch only
 * overlapped cells, and [nearest] expands ring by ring from the query
 * cell until no unexplored cell can contain a closer centre.
 *
 * Determinism: every result is ordered by distance (nearest) or id
 * (point/rect), with id as the tie-breaker, so parallel builds and
 * repeated queries return identical order. Not thread-safe; build
 * once, then read, or synchronise externally.
 */
class SpatialIndex<T>(
    val cellSizePerMille: Int = DEFAULT_CELL_SIZE,
) {
    init {
        require(cellSizePerMille in 1..1000) { "cell size must be 1..1000" }
    }

    private val cols = ceil(1000.0 / cellSizePerMille).toInt()
    private val rows = cols
    private val cells: Array<MutableSet<Long>> =
        Array(cols * rows) { LinkedHashSet() }
    private val entries = HashMap<Long, IndexedPosition<T>>()

    val size: Int get() = entries.size

    fun isEmpty(): Boolean = entries.isEmpty()

    /** Insert, replacing any existing position with the same [id]. */
    fun insert(id: Long, bounds: Bounds, value: T) {
        remove(id)
        val entry = IndexedPosition(id, clamp(bounds), value)
        entries[id] = entry
        forEachCell(entry.bounds) { cell -> cells[cell].add(id) }
    }

    fun insert(entry: IndexedPosition<T>) =
        insert(entry.id, entry.bounds, entry.value)

    /** Move/replace a position; identical to [insert] by design. */
    fun update(id: Long, bounds: Bounds, value: T) =
        insert(id, bounds, value)

    fun remove(id: Long): Boolean {
        val old = entries.remove(id) ?: return false
        forEachCell(old.bounds) { cell -> cells[cell].remove(id) }
        return true
    }

    fun clear() {
        entries.clear()
        cells.forEach { it.clear() }
    }

    operator fun get(id: Long): IndexedPosition<T>? = entries[id]

    /** Positions whose bounds contain the per-mille point, by id. */
    fun atPoint(x: Int, y: Int): List<IndexedPosition<T>> {
        val cell = cellIndex(cellOf(x), cellOf(y))
        return cells[cell]
            .mapNotNull { entries[it] }
            .filter { contains(it.bounds, x, y) }
            .sortedBy { it.id }
    }

    /** Positions whose bounds intersect [rect] (per-mille), by id. */
    fun inRect(rect: Bounds): List<IndexedPosition<T>> {
        val query = clamp(rect)
        val found = LinkedHashSet<Long>()
        forEachCell(query) { cell -> found.addAll(cells[cell]) }
        return found
            .mapNotNull { entries[it] }
            .filter { intersects(it.bounds, query) }
            .sortedBy { it.id }
    }

    /**
     * The [k] nearest positions to a per-mille point, by centre
     * distance then id. Expanding-ring search: rings of cells around
     * the query cell are opened until the k-th best centre is closer
     * than the boundary of the searched square, at which point no
     * unexplored position can beat it. Exact, not approximate —
     * asserted against brute force at 100,000 positions in tests.
     */
    fun nearest(x: Int, y: Int, k: Int): List<IndexedPosition<T>> {
        if (k <= 0 || entries.isEmpty()) return emptyList()
        val qx = x.coerceIn(0, 1000)
        val qy = y.coerceIn(0, 1000)
        val cx = cellOf(qx)
        val cy = cellOf(qy)
        val seen = HashSet<Long>()
        val candidates = ArrayList<IndexedPosition<T>>()
        val maxRing = max(cols, rows)
        var ring = 0
        while (ring <= maxRing) {
            val left = max(0, cx - ring)
            val right = min(cols - 1, cx + ring)
            val top = max(0, cy - ring)
            val bottom = min(rows - 1, cy + ring)
            for (cellY in top..bottom) {
                for (cellX in left..right) {
                    if (ring > 0 &&
                        cellX > left && cellX < right &&
                        cellY > top && cellY < bottom
                    ) {
                        continue // interior already searched
                    }
                    for (id in cells[cellIndex(cellX, cellY)]) {
                        if (seen.add(id)) {
                            entries[id]?.let { candidates.add(it) }
                        }
                    }
                }
            }
            val searchedAll = left == 0 && right == cols - 1 &&
                top == 0 && bottom == rows - 1
            if (searchedAll) break
            if (candidates.size >= k) {
                val kth = topK(candidates, k, qx, qy).last()
                val kthDistance = centreDistance(kth.bounds, qx, qy)
                // Distance from the point to outside the searched
                // square; an unseen centre lies beyond it.
                var boundary = Double.MAX_VALUE
                if (left > 0) {
                    boundary = min(boundary, qx - left * cellSizePerMille.toDouble())
                }
                if (right < cols - 1) {
                    boundary = min(
                        boundary,
                        (right + 1) * cellSizePerMille.toDouble() - qx,
                    )
                }
                if (top > 0) {
                    boundary = min(boundary, qy - top * cellSizePerMille.toDouble())
                }
                if (bottom < rows - 1) {
                    boundary = min(
                        boundary,
                        (bottom + 1) * cellSizePerMille.toDouble() - qy,
                    )
                }
                if (kthDistance < boundary) break
            }
            ring++
        }
        return topK(candidates, k, qx, qy)
    }

    /** Bounded-heap top-k: dense clusters never force a full sort. */
    private fun topK(
        candidates: List<IndexedPosition<T>>,
        k: Int,
        x: Int,
        y: Int,
    ): List<IndexedPosition<T>> {
        val order = nearestComparator(x, y)
        if (candidates.size <= k) return candidates.sortedWith(order)
        val heap = PriorityQueue<IndexedPosition<T>>(k, order.reversed())
        for (candidate in candidates) {
            if (heap.size < k) {
                heap.add(candidate)
            } else if (order.compare(candidate, heap.peek()) < 0) {
                heap.poll()
                heap.add(candidate)
            }
        }
        return heap.sortedWith(order)
    }

    private fun nearestComparator(
        x: Int,
        y: Int,
    ): Comparator<IndexedPosition<T>> =
        compareBy<IndexedPosition<T>> { centreDistance(it.bounds, x, y) }
            .thenBy { it.id }

    private fun centreDistance(bounds: Bounds, x: Int, y: Int): Double {
        val dx = (bounds.left + bounds.right) / 2.0 - x
        val dy = (bounds.top + bounds.bottom) / 2.0 - y
        return sqrt(dx * dx + dy * dy)
    }

    private fun contains(bounds: Bounds, x: Int, y: Int): Boolean {
        val inX = if (bounds.width > 0) {
            x in bounds.left until bounds.right
        } else {
            x == bounds.left
        }
        val inY = if (bounds.height > 0) {
            y in bounds.top until bounds.bottom
        } else {
            y == bounds.top
        }
        return inX && inY
    }

    private fun intersects(a: Bounds, b: Bounds): Boolean {
        val overlapX = min(a.right, b.right) > max(a.left, b.left) ||
            (a.width == 0 && a.left in b.left..b.right) ||
            (b.width == 0 && b.left in a.left..a.right)
        val overlapY = min(a.bottom, b.bottom) > max(a.top, b.top) ||
            (a.height == 0 && a.top in b.top..b.bottom) ||
            (b.height == 0 && b.top in a.top..a.bottom)
        return overlapX && overlapY
    }

    private fun clamp(bounds: Bounds): Bounds {
        val left = bounds.left.coerceIn(0, 1000)
        val top = bounds.top.coerceIn(0, 1000)
        val right = bounds.right.coerceIn(left, 1000)
        val bottom = bounds.bottom.coerceIn(top, 1000)
        return Bounds(left, top, right, bottom)
    }

    private fun cellOf(coordinate: Int): Int =
        (coordinate.coerceIn(0, 1000) / cellSizePerMille)
            .coerceIn(0, cols - 1)

    private fun cellIndex(cellX: Int, cellY: Int): Int =
        cellY * cols + cellX

    private inline fun forEachCell(bounds: Bounds, action: (Int) -> Unit) {
        val left = cellOf(bounds.left)
        val top = cellOf(bounds.top)
        val right = if (bounds.right > bounds.left) {
            cellOf(bounds.right - 1)
        } else {
            left
        }
        val bottom = if (bounds.bottom > bounds.top) {
            cellOf(bounds.bottom - 1)
        } else {
            top
        }
        for (cellY in top..bottom) {
            for (cellX in left..right) {
                action(cellIndex(cellX, cellY))
            }
        }
    }

    companion object {
        const val DEFAULT_CELL_SIZE = 50

        /** Convert pixel bounds to per-mille screen coordinates. */
        fun toPerMille(
            bounds: Bounds,
            screenWidth: Int,
            screenHeight: Int,
        ): Bounds {
            val width = screenWidth.coerceAtLeast(1)
            val height = screenHeight.coerceAtLeast(1)
            fun x(value: Int) =
                (value.toFloat() * 1000f / width).roundToInt()
                    .coerceIn(0, 1000)
            fun y(value: Int) =
                (value.toFloat() * 1000f / height).roundToInt()
                    .coerceIn(0, 1000)
            val left = x(bounds.left)
            val top = y(bounds.top)
            return Bounds(
                left = left,
                top = top,
                right = max(left, x(bounds.right)),
                bottom = max(top, y(bounds.bottom)),
            )
        }

        /** Cell size targeting roughly 64 positions per cell. */
        fun adaptiveCellSize(count: Int): Int {
            if (count <= 64) return DEFAULT_CELL_SIZE
            val cellsPerSide = sqrt(count / 64.0)
            return (1000.0 / cellsPerSide).roundToInt().coerceIn(10, 100)
        }

        /**
         * Index [elements] (pixel bounds) in per-mille space; ids are
         * list indices, which is also the deterministic tie-breaker.
         */
        fun fromElements(
            elements: List<EyeElement>,
            screenWidth: Int,
            screenHeight: Int,
            cellSizePerMille: Int = adaptiveCellSize(elements.size),
        ): SpatialIndex<EyeElement> {
            val index = SpatialIndex<EyeElement>(cellSizePerMille)
            elements.forEachIndexed { id, element ->
                index.insert(
                    id.toLong(),
                    toPerMille(element.bounds, screenWidth, screenHeight),
                    element,
                )
            }
            return index
        }

        /**
         * Same index, per-mille conversion fanned out over the worker
         * mesh in position shards; insertion merge is index-ordered,
         * so the index is identical to [fromElements].
         */
        suspend fun fromElementsParallel(
            elements: List<EyeElement>,
            screenWidth: Int,
            screenHeight: Int,
            mesh: WorkerMesh,
            lane: Lane = Lane.HIGH,
        ): SpatialIndex<EyeElement> {
            val converted = mesh.mapParallel(
                elements.withIndex().toList(),
                lane,
            ) { (id, element) ->
                IndexedPosition(
                    id.toLong(),
                    toPerMille(element.bounds, screenWidth, screenHeight),
                    element,
                )
            }
            val index = SpatialIndex<EyeElement>(
                adaptiveCellSize(elements.size),
            )
            converted.forEach { index.insert(it) }
            return index
        }
    }
}
