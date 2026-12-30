package com.aetheros.vision

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Classical (non-ML) quality measurements of one image.
 *
 * [sharpness] is the variance of the grayscale Laplacian (higher = sharper),
 * [brightness] the mean grayscale value in 0..255, [contrast] the grayscale
 * standard deviation, [colorfulness] the Hasler–Süsstrunk metric.
 */
data class ImageMetrics(
    val sharpness: Double,
    val brightness: Double,
    val contrast: Double,
    val colorfulness: Double,
    val width: Int,
    val height: Int,
)

/**
 * Pixel-statistics image quality analysis. This is a documented heuristic,
 * not a VLM: it can tell a blurred/dark/washed-out frame from a crisp one,
 * but it knows nothing about what the image shows.
 */
object ImageQuality {

    /**
     * Analyses [pixels] (ARGB ints, row-major, at least width*height long).
     *
     * Large images are sampled on a stride so the sampled grid stays around
     * [MAX_SAMPLED_DIMENSION] per side; sharpness is then measured on that
     * grid, which keeps ordering (sharp vs blurred) intact while bounding cost.
     */
    fun analyze(pixels: IntArray, width: Int, height: Int): ImageMetrics {
        require(width > 0 && height > 0) { "width/height must be positive, got ${width}x$height" }
        require(pixels.size >= width * height) {
            "pixels.size=${pixels.size} smaller than width*height=${width * height}"
        }

        val step = maxOf(1, maxOf(width, height) / MAX_SAMPLED_DIMENSION)
        val sampledWidth = (width + step - 1) / step
        val sampledHeight = (height + step - 1) / step

        val gray = DoubleArray(sampledWidth * sampledHeight)
        var graySum = 0.0
        var graySumSquares = 0.0
        var rgSum = 0.0
        var rgSumSquares = 0.0
        var ybSum = 0.0
        var ybSumSquares = 0.0

        var out = 0
        var y = 0
        while (y < height) {
            var x = 0
            val rowOffset = y * width
            while (x < width) {
                val pixel = pixels[rowOffset + x]
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF

                val luminance = 0.299 * r + 0.587 * g + 0.114 * b
                gray[out++] = luminance
                graySum += luminance
                graySumSquares += luminance * luminance

                // Hasler–Süsstrunk opponent channels.
                val rg = (r - g).toDouble()
                val yb = 0.5 * (r + g) - b
                rgSum += rg
                rgSumSquares += rg * rg
                ybSum += yb
                ybSumSquares += yb * yb

                x += step
            }
            y += step
        }

        val count = gray.size.toDouble()
        val brightness = graySum / count
        val grayVariance = (graySumSquares / count) - brightness * brightness
        val contrast = sqrt(if (grayVariance > 0.0) grayVariance else 0.0)

        val rgMean = rgSum / count
        val ybMean = ybSum / count
        val rgVariance = (rgSumSquares / count) - rgMean * rgMean
        val ybVariance = (ybSumSquares / count) - ybMean * ybMean
        val colorfulness =
            sqrt(maxOf(0.0, rgVariance) + maxOf(0.0, ybVariance)) +
                0.3 * sqrt(rgMean * rgMean + ybMean * ybMean)

        return ImageMetrics(
            sharpness = laplacianVariance(gray, sampledWidth, sampledHeight),
            brightness = brightness,
            contrast = contrast,
            colorfulness = colorfulness,
            width = width,
            height = height,
        )
    }

    /**
     * Combines [ImageMetrics] into a 0..100 heuristic score:
     *  - sharpness up to 40 pts, log-scaled (variance spans orders of magnitude);
     *  - brightness up to 25 pts, best near mid-gray 128;
     *  - contrast up to 20 pts, Gaussian around a stddev of ~60;
     *  - colorfulness up to 15 pts, saturating at a metric value of ~80.
     *
     * Heuristic only — a sharp, well-exposed photo of nothing scores high.
     * Semantic judgement is the VLM's job, behind [KeyframeInspector].
     */
    fun aestheticScore(metrics: ImageMetrics): Double {
        val sharpnessScore = 40.0 *
            (ln(1.0 + metrics.sharpness) / ln(1.0 + SHARPNESS_REFERENCE))
                .coerceIn(0.0, 1.0)

        val brightnessScore = 25.0 *
            (1.0 - abs(metrics.brightness - 128.0) / 128.0).coerceIn(0.0, 1.0)

        val contrastDelta = metrics.contrast - CONTRAST_IDEAL
        val contrastScore = 20.0 *
            exp(-(contrastDelta * contrastDelta) / (2.0 * CONTRAST_SIGMA * CONTRAST_SIGMA))

        val colorfulnessScore = 15.0 *
            (metrics.colorfulness / COLORFULNESS_REFERENCE).coerceIn(0.0, 1.0)

        return (sharpnessScore + brightnessScore + contrastScore + colorfulnessScore)
            .coerceIn(0.0, 100.0)
    }

    /** Variance of the 4-neighbour Laplacian over the interior of [gray]. */
    private fun laplacianVariance(gray: DoubleArray, width: Int, height: Int): Double {
        if (width < 3 || height < 3) return 0.0
        var sum = 0.0
        var sumSquares = 0.0
        var count = 0L
        for (y in 1 until height - 1) {
            val row = y * width
            for (x in 1 until width - 1) {
                val laplacian = 4.0 * gray[row + x] -
                    gray[row + x - 1] - gray[row + x + 1] -
                    gray[row - width + x] - gray[row + width + x]
                sum += laplacian
                sumSquares += laplacian * laplacian
                count++
            }
        }
        if (count == 0L) return 0.0
        val mean = sum / count
        val variance = (sumSquares / count) - mean * mean
        return if (variance > 0.0) variance else 0.0
    }

    private const val MAX_SAMPLED_DIMENSION = 1024
    private const val SHARPNESS_REFERENCE = 1000.0
    private const val CONTRAST_IDEAL = 60.0
    private const val CONTRAST_SIGMA = 40.0
    private const val COLORFULNESS_REFERENCE = 80.0
}
