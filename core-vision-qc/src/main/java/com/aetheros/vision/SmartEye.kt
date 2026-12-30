package com.aetheros.vision

import com.aetheros.common.ProtectedZones
import com.aetheros.reflex.AetherAccessibilityService
import com.aetheros.reflex.KillSwitch

/**
 * The Smart Eye: layered on-device perception that beats cloud pixel
 * vision by never sending the screen anywhere.
 *
 * L1 semantic tree (exact) -> L2 screenshot (API 30+) -> L3 ML Kit OCR
 * (bundled, offline) -> L4 fusion -> L5 grounding -> L6 temporal delta.
 * L7 VLM is an interface slot only (see [SmartEyeVlm]).
 *
 * Safety shape is unchanged: protected packages are never screenshotted
 * or OCR'd, and the kill switch stops perception-driven action paths.
 * Screen analysis only: no face recognition, no identification.
 */
object SmartEye {

    /**
     * One fused frame of the current screen, or null when the reflex
     * service is off or the foreground package is protected. OCR runs
     * only when a screenshot is available; tree-only frames are honest
     * partial perception, never padded with invented elements.
     */
    suspend fun captureFrame(): EyeFrame? {
        val snapshot = AetherAccessibilityService.currentSnapshot() ?: return null
        if (ProtectedZones.isProtectedPackage(snapshot.packageName)) return null

        val treeElements = EyeFusion.fromTree(snapshot.root)
        val ocrElements = if (KillSwitch.isEngaged()) {
            emptyList()
        } else {
            AetherAccessibilityService.takeScreenshotBitmap()
                ?.let { bitmap ->
                    try {
                        OcrEngine.recognize(bitmap)
                    } finally {
                        bitmap.recycle()
                    }
                }
                ?: emptyList()
        }
        return EyeFrame(
            packageName = snapshot.packageName,
            timestampMs = System.currentTimeMillis(),
            elements = EyeFusion.fuse(treeElements, ocrElements),
            screenHash = snapshot.zobristHash,
        )
    }

    /** Capture a frame and ground a spoken description in it. */
    suspend fun ground(description: String): Pair<EyeFrame, GroundingResult>? {
        val frame = captureFrame() ?: return null
        return frame to EyeGrounding.resolve(description, frame.elements)
    }
}
