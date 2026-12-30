package com.aetheros.vision

import com.aetheros.reflex.UiNodeSnapshot

/**
 * L4 fusion: merge L1 tree elements with L3 OCR elements into one set.
 *
 * The tree is exact (real bounds, real clickability) but blind where an
 * app draws text without accessibility nodes (canvas, games, images,
 * WebView internals). OCR sees that text but with approximate bounds.
 * Fusion keeps both, deduping overlaps: when an OCR element overlaps a
 * tree element with IoU > [DEDUPE_IOU], the tree element wins (exact
 * beats approximate); OCR-only elements survive with their confidence.
 * Pure Kotlin, unit-tested.
 */
object EyeFusion {

    const val DEDUPE_IOU = 0.5f

    /** L1: visible, labelled tree nodes as eye elements. */
    fun fromTree(root: UiNodeSnapshot?): List<EyeElement> {
        if (root == null) return emptyList()
        return root.flatten()
            .filter { it.visible && it.bounds.isValid }
            .mapNotNull { node ->
                val label = node.text?.trim()?.takeIf { it.isNotEmpty() }
                    ?: node.contentDescription?.trim()?.takeIf { it.isNotEmpty() }
                    ?: return@mapNotNull null
                EyeElement(
                    text = label,
                    bounds = node.bounds,
                    source = EyeSource.TREE,
                    confidence = 1.0f,
                    clickable = node.clickable,
                )
            }
    }

    /** Merge tree + OCR, dedupe by overlap, tree wins ties. */
    fun fuse(tree: List<EyeElement>, ocr: List<EyeElement>): List<EyeElement> {
        val kept = ArrayList<EyeElement>(tree.size + ocr.size)
        kept.addAll(tree)
        for (candidate in ocr) {
            if (!candidate.bounds.isValid || candidate.text.isBlank()) continue
            val duplicate = kept.any { existing ->
                iou(existing.bounds, candidate.bounds) > DEDUPE_IOU &&
                    (existing.source == EyeSource.TREE ||
                        existing.confidence >= candidate.confidence)
            }
            if (!duplicate) {
                // A stronger OCR element replaces a weaker overlapping one.
                kept.removeAll { existing ->
                    existing.source == EyeSource.OCR &&
                        iou(existing.bounds, candidate.bounds) > DEDUPE_IOU
                }
                kept.add(candidate)
            }
        }
        return kept
    }
}
