package com.aetheros.vision

import android.graphics.Bitmap
import com.aetheros.common.Bounds
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * L3 OCR: ML Kit Text Recognition, bundled model
 * (com.google.mlkit:text-recognition), fully on-device and offline,
 * forever-free. Sees text the accessibility tree cannot: canvas-drawn
 * UI, games, images, WebView internals.
 *
 * Screen text only — no face recognition or identification. Lines are
 * returned as [EyeElement]s with their bounding boxes; confidence is
 * the recognizer's per-line confidence where the model reports it.
 * Failure returns an empty list, never invented text.
 */
object OcrEngine {

    suspend fun recognize(bitmap: Bitmap): List<EyeElement> {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        try {
            val image = InputImage.fromBitmap(bitmap, 0)
            // Explicit Text? type: ML Kit returns a Play-services
            // Task<Text>; never reference Task directly (that was the
            // CI unresolved-reference failure), bridge via listeners.
            val result = suspendCancellableCoroutine<Text?> { continuation ->
                recognizer.process(image)
                    .addOnSuccessListener { text ->
                        if (continuation.isActive) continuation.resume(text)
                    }
                    .addOnFailureListener {
                        if (continuation.isActive) continuation.resume(null)
                    }
                    .addOnCanceledListener {
                        if (continuation.isActive) continuation.resume(null)
                    }
            } ?: return emptyList()

            val elements = ArrayList<EyeElement>()
            for (block in result.textBlocks) {
                for (line in block.lines) {
                    val box = line.boundingBox ?: continue
                    val label = line.text.trim()
                    if (label.isEmpty()) continue
                    val bounds = Bounds(box.left, box.top, box.right, box.bottom)
                    if (!bounds.isValid) continue
                    elements.add(
                        EyeElement(
                            text = label,
                            bounds = bounds,
                            source = EyeSource.OCR,
                            confidence = line.confidence.coerceIn(0f, 1f),
                            clickable = false,
                        ),
                    )
                }
            }
            return elements
        } catch (e: Exception) {
            return emptyList()
        } finally {
            try {
                recognizer.close()
            } catch (e: Exception) {
                // Close failure must not mask the OCR result.
            }
        }
    }
}
