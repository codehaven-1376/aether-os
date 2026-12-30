package com.aetheros.vision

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

    fun diff(before: EyeFrame, after: EyeFrame): EyeDeltaResult {
        val beforeByText = before.elements.groupBy { normalize(it.text) }
        val afterByText = after.elements.groupBy { normalize(it.text) }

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
