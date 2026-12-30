package com.aetheros.lab

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Radix-2 FFT utilities (iterative Cooley-Tukey, decimation in time).
 *
 * Input whose length is not a power of two is zero-padded up to the next
 * power of two (never truncated, so no samples are silently dropped).
 * A Hann window is applied to the real samples before padding to reduce
 * spectral leakage.
 */
object Fft {

    /**
     * Magnitude spectrum of [input]: `result[k]` is the magnitude of bin `k`
     * for `k in 0..N/2`, where `N` is the padded FFT size. Bin `k`
     * corresponds to frequency `k * sampleRate / N`. Magnitudes are not
     * normalised. Empty input returns an empty array.
     */
    fun magnitudeSpectrum(input: DoubleArray): DoubleArray {
        if (input.isEmpty()) return DoubleArray(0)
        var n = 1
        while (n < input.size) n = n shl 1

        val re = DoubleArray(n)
        val im = DoubleArray(n)
        for (i in input.indices) {
            val window = if (input.size > 1) {
                0.5 * (1.0 - cos(2.0 * PI * i / (input.size - 1)))
            } else {
                1.0
            }
            re[i] = input[i] * window
        }

        fftInPlace(re, im)

        val half = n / 2
        return DoubleArray(half + 1) { k -> hypot(re[k], im[k]) }
    }

    /**
     * Frequency (Hz) of the strongest spectral bin in [input] sampled at
     * [sampleRate] Hz. Resolution is `sampleRate / N` (N = padded size), so
     * the result is the nearest bin centre, not an interpolated estimate.
     * Returns 0.0 for empty or all-zero input.
     */
    fun peakFrequency(input: DoubleArray, sampleRate: Double): Double {
        if (input.isEmpty() || sampleRate <= 0.0) return 0.0
        val spectrum = magnitudeSpectrum(input)
        var peakBin = 0
        var peakMagnitude = 0.0
        for (k in spectrum.indices) {
            if (spectrum[k] > peakMagnitude) {
                peakMagnitude = spectrum[k]
                peakBin = k
            }
        }
        if (peakMagnitude == 0.0) return 0.0
        val fftSize = (spectrum.size - 1) * 2
        if (fftSize <= 0) return 0.0
        return peakBin * sampleRate / fftSize
    }

    /** Iterative radix-2 FFT; [re]/[im] length must be a power of two. */
    private fun fftInPlace(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        if (n <= 1) return

        // Bit-reversal permutation.
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tmpRe = re[i]; re[i] = re[j]; re[j] = tmpRe
                val tmpIm = im[i]; im[i] = im[j]; im[j] = tmpIm
            }
        }

        // Butterfly stages.
        var length = 2
        while (length <= n) {
            val angle = -2.0 * PI / length
            val wLenRe = cos(angle)
            val wLenIm = sin(angle)
            var i = 0
            while (i < n) {
                var wRe = 1.0
                var wIm = 0.0
                val half = length / 2
                for (k in 0 until half) {
                    val uRe = re[i + k]
                    val uIm = im[i + k]
                    val vRe = re[i + k + half] * wRe - im[i + k + half] * wIm
                    val vIm = re[i + k + half] * wIm + im[i + k + half] * wRe
                    re[i + k] = uRe + vRe
                    im[i + k] = uIm + vIm
                    re[i + k + half] = uRe - vRe
                    im[i + k + half] = uIm - vIm
                    val nextWRe = wRe * wLenRe - wIm * wLenIm
                    wIm = wRe * wLenIm + wIm * wLenRe
                    wRe = nextWRe
                }
                i += length
            }
            length = length shl 1
        }
    }
}
