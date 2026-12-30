package com.aetheros.vision

import com.aetheros.common.Bounds
import kotlin.math.max
import kotlin.math.min

/**
 * Smart Eye unified perception model.
 *
 * Skydive-style systems stream pixels to a cloud vision model and guess
 * coordinates. The Smart Eye stays on device and layers exact sources:
 * L1 semantic accessibility tree, L2 screenshot, L3 on-device OCR,
 * L4 fusion into [EyeElement]s, L5 semantic grounding of a spoken
 * description, L6 temporal delta between frames, L7 a VLM slot that is
 * interface-only until a real local model ships.
 *
 * Screen analysis only: no face recognition, no identification, no
 * living-being generation anywhere in this layer.
 */

enum class EyeSource { TREE, OCR, CANVAS }

/** One perceived screen element, whatever layer saw it. */
data class EyeElement(
    val text: String,
    val bounds: Bounds,
    val source: EyeSource,
    /** 0..1. Tree nodes are exact (1.0); OCR carries recognizer confidence. */
    val confidence: Float,
    val clickable: Boolean,
    /**
     * Stable learning identity when the source has one (canvas
     * virtual nodes: role + fingerprint). Null for tree/OCR, where
     * graph learning falls back to text/cell keys.
     */
    val identityKey: String? = null,
)

/** One fused perception of the screen at a moment. */
data class EyeFrame(
    val packageName: String,
    val timestampMs: Long,
    val elements: List<EyeElement>,
    val screenHash: Long,
)

/** Intersection-over-union of two bounds, 0..1. */
fun iou(a: Bounds, b: Bounds): Float {
    val left = max(a.left, b.left)
    val top = max(a.top, b.top)
    val right = min(a.right, b.right)
    val bottom = min(a.bottom, b.bottom)
    if (right <= left || bottom <= top) return 0f
    val intersection = (right - left).toFloat() * (bottom - top)
    val union = a.width.toFloat() * a.height + b.width.toFloat() * b.height - intersection
    return if (union <= 0f) 0f else intersection / union
}
