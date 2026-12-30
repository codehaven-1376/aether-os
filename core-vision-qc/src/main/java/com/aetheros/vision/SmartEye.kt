package com.aetheros.vision

import android.graphics.Bitmap
import com.aetheros.common.AetherWorkers
import com.aetheros.common.Lane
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
                        // Byte governor: a screenshot is megabytes in
                        // flight; it spends HIGH-lane budget and holds
                        // in-flight cap while OCR reads it, so crore-
                        // scale frame streams queue instead of OOMing.
                        val bytes = bitmap.width.toLong() *
                            bitmap.height * 4L
                        AetherWorkers.bytes.acquire(Lane.HIGH, bytes)
                        AetherWorkers.bytes.withInFlight(Lane.HIGH, bytes) {
                            OcrEngine.recognize(bitmap)
                        }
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

    /**
     * Tree-only frame, no screenshot, no OCR: the millisecond path.
     * This is the Tier-1 judge input (ScenePacket text) and the Tier-0
     * exact check; pixels are only captured when a tier needs them.
     */
    fun treeFrame(): EyeFrame? {
        val snapshot = AetherAccessibilityService.currentSnapshot() ?: return null
        if (ProtectedZones.isProtectedPackage(snapshot.packageName)) return null
        return EyeFrame(
            packageName = snapshot.packageName,
            timestampMs = System.currentTimeMillis(),
            elements = EyeFusion.fromTree(snapshot.root),
            screenHash = snapshot.zobristHash,
        )
    }

    /**
     * Tier-2 pixel packet through the worker mesh + byte governor:
     * tile analysis parallelises over thousands of virtual workers,
     * the frame's bytes spend HIGH-lane budget under the in-flight
     * cap, and only the machine packet (KB) comes out the other side.
     * Caller owns [bitmap] and recycles it.
     */
    suspend fun pixelPacket(
        bitmap: Bitmap,
        previous: PixelFrame?,
        elements: List<EyeElement>,
    ): PixelFrame {
        val bytes = bitmap.width.toLong() * bitmap.height * 4L
        AetherWorkers.bytes.acquire(Lane.HIGH, bytes)
        val packet = AetherWorkers.bytes.withInFlight(Lane.HIGH, bytes) {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(
                pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height,
            )
            PixelPacket.encodeParallel(
                width = bitmap.width,
                height = bitmap.height,
                pixels = pixels,
                previous = previous,
                elements = elements,
                timestampMs = System.currentTimeMillis(),
            )
        }
        AetherWorkers.bytes.recordOut(
            Lane.HIGH,
            PixelPacket.renderText(packet).toByteArray(Charsets.UTF_8)
                .size.toLong(),
        )
        return packet
    }

    /** Canvas capture result: tracked objects + eye frame + preview. */
    data class CanvasCapture(
        val canvas: CanvasFrame,
        val eyeFrame: EyeFrame,
        val previewMatches: Boolean,
        val previewDiff: Float,
    )

    /**
     * Canvas/game perception: when the tree is blind (<3 labelled
     * elements), segment the screenshot into tracked objects and
     * expose them as a virtual node tree. The returned [EyeFrame]
     * feeds grounding/ScenePacket/judge exactly like a node screen.
     * Protected packages and the kill switch stop this exactly as
     * they stop OCR. [tracker] carries object identity across calls.
     */
    suspend fun captureCanvas(
        tracker: CanvasObjectTracker,
    ): CanvasCapture? {
        val snapshot = AetherAccessibilityService.currentSnapshot()
            ?: return null
        if (ProtectedZones.isProtectedPackage(snapshot.packageName)) {
            return null
        }
        if (KillSwitch.isEngaged()) return null
        val bitmap = AetherAccessibilityService.takeScreenshotBitmap()
            ?: return null
        return try {
            val bytes = bitmap.width.toLong() * bitmap.height * 4L
            AetherWorkers.bytes.acquire(Lane.HIGH, bytes)
            AetherWorkers.bytes.withInFlight(Lane.HIGH, bytes) {
                val ocr = OcrEngine.recognize(bitmap)
                val pixels = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(
                    pixels, 0, bitmap.width, 0, 0,
                    bitmap.width, bitmap.height,
                )
                val packet = PixelPacket.encodeParallel(
                    width = bitmap.width,
                    height = bitmap.height,
                    pixels = pixels,
                    elements = ocr,
                    timestampMs = System.currentTimeMillis(),
                )
                val segmented = CanvasObjectEngine.segment(
                    width = bitmap.width,
                    height = bitmap.height,
                    pixels = pixels,
                    ocrElements = ocr,
                    packet = packet,
                    timestampMs = System.currentTimeMillis(),
                )
                val tracked = tracker.update(segmented)
                val eyeFrame = tracked.toEyeFrame(
                    snapshot.packageName, snapshot.zobristHash,
                )
                val diff = PreviewVerify.diff(
                    packet, pixels, eyeFrame.elements,
                )
                CanvasCapture(
                    canvas = tracked,
                    eyeFrame = eyeFrame,
                    previewMatches = diff.matches,
                    previewDiff = diff.meanAbsDiff,
                )
            }
        } finally {
            bitmap.recycle()
        }
    }

    /** Capture a frame and ground a spoken description in it. */
    suspend fun ground(description: String): Pair<EyeFrame, GroundingResult>? {
        val frame = captureFrame() ?: return null
        return frame to EyeGrounding.resolveParallel(
            description, frame.elements, AetherWorkers.mesh,
        )
    }
}
