package com.aetheros.vision

import com.aetheros.common.Lane
import com.aetheros.common.WorkerMesh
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

    /**
     * Same fusion, overlap discovery fanned out over the worker mesh.
     *
     * Sequential [fuse] scans every kept element per OCR candidate —
     * quadratic at lacs of positions. Here a [SpatialIndex] over all
     * elements answers "what overlaps this candidate" from grid cells,
     * overlap pairs are computed in parallel shards, and the merge
     * decision then replays in original OCR order over those pairs, so
     * the result is identical to [fuse] regardless of worker order.
     */
    suspend fun fuseParallel(
        tree: List<EyeElement>,
        ocr: List<EyeElement>,
        mesh: WorkerMesh,
        lane: Lane = Lane.HIGH,
    ): List<EyeElement> {
        val validOcr = ocr.filter {
            it.bounds.isValid && it.text.isNotBlank()
        }
        if (validOcr.isEmpty()) return tree
        val all = tree + validOcr
        val width = maxOf(all.maxOfOrNull { it.bounds.right } ?: 0, 1)
        val height = maxOf(all.maxOfOrNull { it.bounds.bottom } ?: 0, 1)
        val index = SpatialIndex.fromElementsParallel(
            all, width, height, mesh, lane,
        )
        // overlaps[i] = ids (tree 0..t-1, ocr t..) overlapping OCR i
        // with IoU > DEDUPE_IOU, computed in parallel shards.
        val overlaps = mesh.mapParallel(
            validOcr.withIndex().toList(), lane,
        ) { (ocrIndex, candidate) ->
            val query = SpatialIndex.toPerMille(
                candidate.bounds, width, height,
            )
            // Expand by 2 per-mille: quantization must never hide a
            // true overlap; exact IoU below does the real filtering.
            val expanded = com.aetheros.common.Bounds(
                (query.left - 2).coerceAtLeast(0),
                (query.top - 2).coerceAtLeast(0),
                (query.right + 2).coerceAtMost(1000),
                (query.bottom + 2).coerceAtMost(1000),
            )
            index.inRect(expanded)
                .map { it.id.toInt() }
                .filter { id ->
                    id != tree.size + ocrIndex &&
                        iou(all[id].bounds, candidate.bounds) > DEDUPE_IOU
                }
        }
        // Deterministic replay of the sequential decision.
        val kept = BooleanArray(all.size) { it < tree.size }
        val keptOrder = ArrayList<Int>(tree.indices.toList())
        validOcr.forEachIndexed { ocrIndex, candidate ->
            val overlapping = overlaps[ocrIndex].filter { kept[it] }
            val duplicate = overlapping.any { id ->
                all[id].source == EyeSource.TREE ||
                    all[id].confidence >= candidate.confidence
            }
            if (!duplicate) {
                for (id in overlapping) {
                    if (all[id].source == EyeSource.OCR) kept[id] = false
                }
                val ownId = tree.size + ocrIndex
                kept[ownId] = true
                keptOrder.add(ownId)
            }
        }
        return keptOrder.filter { kept[it] }.map { all[it] }
    }
}
