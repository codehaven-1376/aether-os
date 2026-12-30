package com.aetheros.vision

/**
 * Luminance histograms for cheap frame-to-frame comparison (scene-change /
 * duplicate-frame detection) without any ML model.
 */
object ColorHistogram {

    /**
     * Normalised luminance histogram of [pixels] (ARGB ints) with [bins]
     * buckets over the 0..255 luminance range. For a non-empty input the
     * buckets sum to 1.0; an empty input yields all zeros.
     */
    fun histogram(pixels: IntArray, bins: Int = 16): DoubleArray {
        require(bins > 0) { "bins must be positive, got $bins" }
        val counts = DoubleArray(bins)
        if (pixels.isEmpty()) return counts

        for (pixel in pixels) {
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF
            val luminance = 0.299 * r + 0.587 * g + 0.114 * b
            val bin = (luminance / 256.0 * bins).toInt().coerceIn(0, bins - 1)
            counts[bin] += 1.0
        }

        val total = pixels.size.toDouble()
        for (i in counts.indices) {
            counts[i] /= total
        }
        return counts
    }

    /**
     * Chi-square distance between two histograms of equal length:
     * sum of (a-b)^2 / (a+b) over buckets where a+b > 0. Identical
     * histograms give 0.0; disjoint normalised histograms give 2.0.
     */
    fun histogramDistance(a: DoubleArray, b: DoubleArray): Double {
        require(a.size == b.size) {
            "histograms must have equal length, got ${a.size} and ${b.size}"
        }
        var distance = 0.0
        for (i in a.indices) {
            val sum = a[i] + b[i]
            if (sum > 0.0) {
                val diff = a[i] - b[i]
                distance += diff * diff / sum
            }
        }
        return distance
    }
}
