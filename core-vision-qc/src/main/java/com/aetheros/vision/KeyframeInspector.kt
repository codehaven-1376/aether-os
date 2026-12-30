package com.aetheros.vision

import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Verdict over a set of keyframes.
 *
 * [score] is 0..100, [summary] explains how it was reached, and
 * [interfaceOnly] is true when the verdict came from a placeholder that did
 * not actually inspect anything — callers must not treat such a verdict as a
 * real quality judgement.
 */
data class KeyframeVerdict(
    val score: Double,
    val summary: String,
    val interfaceOnly: Boolean,
)

/** Inspects encoded keyframes (JPEG/PNG bytes) and returns a quality verdict. */
interface KeyframeInspector {
    suspend fun inspect(frames: List<ByteArray>): KeyframeVerdict
}

/**
 * Metrics-based [KeyframeInspector]: decodes each frame with [BitmapFactory],
 * measures it with [ImageQuality], and averages the heuristic scores.
 *
 * This is a real measurement of sharpness/exposure/contrast/colour, so
 * [KeyframeVerdict.interfaceOnly] is false — but it is still not a VLM: it
 * cannot judge composition, content, or whether the right thing is on
 * screen. A VLM-backed inspector will implement this same interface later.
 */
class MetricsKeyframeInspector : KeyframeInspector {

    override suspend fun inspect(frames: List<ByteArray>): KeyframeVerdict =
        withContext(Dispatchers.Default) {
            if (frames.isEmpty()) {
                return@withContext KeyframeVerdict(
                    score = 0.0,
                    summary = "No frames provided; nothing inspected. " +
                        "Metrics-only inspector, VLM not bundled yet.",
                    interfaceOnly = false,
                )
            }

            var decoded = 0
            var undecodable = 0
            var scoreSum = 0.0
            var sharpnessSum = 0.0
            var brightnessSum = 0.0
            var worstScore = Double.MAX_VALUE

            for (frame in frames) {
                val bitmap = try {
                    BitmapFactory.decodeByteArray(frame, 0, frame.size)
                } catch (e: Exception) {
                    null
                }
                if (bitmap == null) {
                    undecodable++
                    continue
                }
                try {
                    val pixels = IntArray(bitmap.width * bitmap.height)
                    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                    val metrics = ImageQuality.analyze(pixels, bitmap.width, bitmap.height)
                    val score = ImageQuality.aestheticScore(metrics)
                    decoded++
                    scoreSum += score
                    sharpnessSum += metrics.sharpness
                    brightnessSum += metrics.brightness
                    if (score < worstScore) worstScore = score
                } finally {
                    bitmap.recycle()
                }
            }

            if (decoded == 0) {
                return@withContext KeyframeVerdict(
                    score = 0.0,
                    summary = "None of the ${frames.size} frame(s) could be decoded; " +
                        "no quality judgement possible. Metrics-only inspector, " +
                        "VLM not bundled yet.",
                    interfaceOnly = false,
                )
            }

            val averageScore = scoreSum / decoded
            KeyframeVerdict(
                score = averageScore,
                summary = "Metrics verdict over $decoded decoded frame(s)" +
                    (if (undecodable > 0) " ($undecodable undecodable)" else "") +
                    ": average score ${format(averageScore)}, worst frame " +
                    "${format(worstScore)}, average sharpness " +
                    "${format(sharpnessSum / decoded)}, average brightness " +
                    "${format(brightnessSum / decoded)}. " +
                    "Pixel-metrics only; VLM inspection not bundled yet.",
                interfaceOnly = false,
            )
        }

    private fun format(value: Double): String = "%.1f".format(value)
}
