package com.aetheros.vision

import com.aetheros.common.Lane
import com.aetheros.common.WorkerMesh
import kotlin.math.abs

/** What changed between two eye frames. */
data class EyeDeltaResult(
    val appeared: List<EyeElement>,
    val disappeared: List<EyeElement>,
    val moved: List<Pair<EyeElement, EyeElement>>,
) {
    val changed: Boolean
        get() = appeared.isNotEmpty() || disappeared.isNotEmpty() || moved.isNotEmpty()
}

/**
 * L6 temporal delta: element-set diff between two [EyeFrame]s.
 *
 * This is the post-action verify upgrade path: instead of only "did the
 * screen hash change", the eye can say what appeared, what disappeared
 * and what moved — including OCR-only text the tree never saw. Elements
 * match by normalised text; a matched pair whose centre moved more than
 * [MOVED_THRESHOLD_PX] (or barely overlaps) counts as moved.
 * Pure Kotlin, unit-tested.
 */
object EyeDelta {

    const val MOVED_THRESHOLD_PX = 24

    fun diff(before: EyeFrame, after: EyeFrame): EyeDeltaResult =
        diffGrouped(
            before.elements.groupBy { normalize(it.text) },
            after.elements.groupBy { normalize(it.text) },
        )

    /**
     * Same delta, normalise+group fanned out over the worker mesh in
     * position shards. Shard maps merge in shard order, preserving
     * within-group element order, so the result is identical to
     * [diff] at lacs of elements.
     */
    suspend fun diffParallel(
        before: EyeFrame,
        after: EyeFrame,
        mesh: WorkerMesh,
        lane: Lane = Lane.HIGH,
    ): EyeDeltaResult = diffGrouped(
        groupParallel(before.elements, mesh, lane),
        groupParallel(after.elements, mesh, lane),
    )

    private suspend fun groupParallel(
        elements: List<EyeElement>,
        mesh: WorkerMesh,
        lane: Lane,
    ): Map<String, List<EyeElement>> {
        if (elements.isEmpty()) return emptyMap()
        val shardSize = maxOf(1, elements.size / (mesh.parallelism * 4))
        val shards = elements.chunked(shardSize)
        val partials = mesh.mapParallel(shards, lane) { shard ->
            shard.groupBy { normalize(it.text) }
        }
        val merged = LinkedHashMap<String, MutableList<EyeElement>>()
        for (partial in partials) {
            for ((text, group) in partial) {
                merged.getOrPut(text) { ArrayList() }.addAll(group)
            }
        }
        return merged
    }

    private fun diffGrouped(
        beforeByText: Map<String, List<EyeElement>>,
        afterByText: Map<String, List<EyeElement>>,
    ): EyeDeltaResult {

        val appeared = ArrayList<EyeElement>()
        val disappeared = ArrayList<EyeElement>()
        val moved = ArrayList<Pair<EyeElement, EyeElement>>()

        for ((text, afterGroup) in afterByText) {
            val beforeGroup = beforeByText[text].orEmpty()
            afterGroup.forEachIndexed { index, element ->
                val previous = beforeGroup.getOrNull(index)
                when {
                    previous == null -> appeared.add(element)
                    isMoved(previous, element) -> moved.add(previous to element)
                }
            }
        }
        for ((text, beforeGroup) in beforeByText) {
            val afterGroup = afterByText[text].orEmpty()
            beforeGroup.forEachIndexed { index, element ->
                if (index >= afterGroup.size) disappeared.add(element)
            }
        }
        return EyeDeltaResult(appeared, disappeared, moved)
    }

    private fun isMoved(a: EyeElement, b: EyeElement): Boolean {
        val dx = abs(a.bounds.centerX - b.bounds.centerX)
        val dy = abs(a.bounds.centerY - b.bounds.centerY)
        return dx > MOVED_THRESHOLD_PX || dy > MOVED_THRESHOLD_PX ||
            iou(a.bounds, b.bounds) < 0.5f
    }

    private fun normalize(text: String): String =
        text.lowercase().replace(Regex("\\s+"), " ").trim()
}
