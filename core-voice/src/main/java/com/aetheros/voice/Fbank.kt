package com.aetheros.voice

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Kaldi-style log mel filterbank features, matching how the 3D-Speaker
 * CAM++ model was trained (torchaudio.compliance.kaldi.fbank defaults:
 * 16 kHz, 25 ms frames, 10 ms shift, 80 mel bins, Povey window,
 * pre-emphasis 0.97, DC removal, snip-edges, log energies), followed by
 * per-utterance mean normalisation over time (the CMN step 3D-Speaker
 * applies before the network). Pure Kotlin, no Android types, so the
 * exact same code runs in unit tests.
 */
object Fbank {

    const val SAMPLE_RATE = 16_000
    const val NUM_MEL_BINS = 80

    private const val FRAME_LENGTH = 400 // 25 ms at 16 kHz
    private const val FRAME_SHIFT = 160 // 10 ms at 16 kHz
    private const val FFT_SIZE = 512
    private const val PREEMPHASIS = 0.97f
    private const val LOW_FREQ = 20f
    private const val ENERGY_FLOOR = 1.1920929e-7f // FLT_EPSILON, kaldi floor

    /**
     * Returns frames x [NUM_MEL_BINS] features, or an empty array when the
     * audio is shorter than one frame. [audio] is PCM16 mono at 16 kHz.
     */
    fun compute(audio: ShortArray): Array<FloatArray> {
        if (audio.size < FRAME_LENGTH) return emptyArray()
        val frameCount = 1 + (audio.size - FRAME_LENGTH) / FRAME_SHIFT
        val window = poveyWindow()
        val melFilters = melFilterbank()
        val features = Array(frameCount) { FloatArray(NUM_MEL_BINS) }

        val frame = FloatArray(FRAME_LENGTH)
        val fftReal = FloatArray(FFT_SIZE)
        val fftImag = FloatArray(FFT_SIZE)

        for (f in 0 until frameCount) {
            val offset = f * FRAME_SHIFT
            var mean = 0f
            for (i in 0 until FRAME_LENGTH) {
                frame[i] = audio[offset + i] / 32768f
                mean += frame[i]
            }
            mean /= FRAME_LENGTH
            // DC removal, then pre-emphasis (kaldi order), then window.
            var previous = frame[0] - mean
            frame[0] = (previous - PREEMPHASIS * previous) * window[0]
            for (i in 1 until FRAME_LENGTH) {
                val current = frame[i] - mean
                frame[i] = (current - PREEMPHASIS * previous) * window[i]
                previous = current
            }

            fftReal.fill(0f)
            fftImag.fill(0f)
            frame.copyInto(fftReal)
            fft(fftReal, fftImag)

            // Power spectrum, bins 0..FFT_SIZE/2.
            val power = FloatArray(FFT_SIZE / 2 + 1)
            for (bin in power.indices) {
                power[bin] = fftReal[bin] * fftReal[bin] +
                    fftImag[bin] * fftImag[bin]
            }
            for (mel in 0 until NUM_MEL_BINS) {
                var energy = 0f
                val filter = melFilters[mel]
                for (bin in power.indices) {
                    val weight = filter[bin]
                    if (weight != 0f) energy += weight * power[bin]
                }
                features[f][mel] = ln(max(energy, ENERGY_FLOOR).toDouble()).toFloat()
            }
        }

        // Per-utterance mean normalisation (CMN) per mel dimension.
        for (mel in 0 until NUM_MEL_BINS) {
            var mean = 0f
            for (f in 0 until frameCount) mean += features[f][mel]
            mean /= frameCount
            for (f in 0 until frameCount) features[f][mel] -= mean
        }
        return features
    }

    private fun poveyWindow(): FloatArray {
        val window = FloatArray(FRAME_LENGTH)
        for (i in 0 until FRAME_LENGTH) {
            val hann = 0.5 - 0.5 * cos(2.0 * PI * i / (FRAME_LENGTH - 1))
            window[i] = hann.pow(0.85).toFloat()
        }
        return window
    }

    private fun melScale(freqHz: Float): Float =
        (1127.0 * ln(1.0 + freqHz / 700.0)).toFloat()

    /** Triangular mel filters over FFT power bins, kaldi construction. */
    private fun melFilterbank(): Array<FloatArray> {
        val numBins = FFT_SIZE / 2 + 1
        val highFreq = SAMPLE_RATE / 2f
        val melLow = melScale(LOW_FREQ)
        val melHigh = melScale(highFreq)
        val melDelta = (melHigh - melLow) / (NUM_MEL_BINS + 1)
        val filters = Array(NUM_MEL_BINS) { FloatArray(numBins) }
        for (mel in 0 until NUM_MEL_BINS) {
            val leftMel = melLow + mel * melDelta
            val centerMel = melLow + (mel + 1) * melDelta
            val rightMel = melLow + (mel + 2) * melDelta
            for (bin in 0 until numBins) {
                val freq = bin * (SAMPLE_RATE / 2f) / (numBins - 1)
                if (freq < LOW_FREQ || freq > highFreq) continue
                val binMel = melScale(freq)
                filters[mel][bin] = when {
                    binMel <= leftMel || binMel >= rightMel -> 0f
                    binMel <= centerMel -> (binMel - leftMel) / (centerMel - leftMel)
                    else -> (rightMel - binMel) / (rightMel - centerMel)
                }
            }
        }
        return filters
    }

    /** Iterative radix-2 FFT, in place. Size must be a power of two. */
    private fun fft(real: FloatArray, imag: FloatArray) {
        val n = real.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                var tmp = real[i]; real[i] = real[j]; real[j] = tmp
                tmp = imag[i]; imag[i] = imag[j]; imag[j] = tmp
            }
        }
        var length = 2
        while (length <= n) {
            val angle = -2.0 * PI / length
            val wReal = cos(angle).toFloat()
            val wImag = sin(angle).toFloat()
            var i = 0
            while (i < n) {
                var curReal = 1f
                var curImag = 0f
                for (k in 0 until length / 2) {
                    val even = i + k
                    val odd = i + k + length / 2
                    val oddReal = real[odd] * curReal - imag[odd] * curImag
                    val oddImag = real[odd] * curImag + imag[odd] * curReal
                    real[odd] = real[even] - oddReal
                    imag[odd] = imag[even] - oddImag
                    real[even] += oddReal
                    imag[even] += oddImag
                    val nextReal = curReal * wReal - curImag * wImag
                    curImag = curReal * wImag + curImag * wReal
                    curReal = nextReal
                }
                i += length
            }
            length = length shl 1
        }
    }

    /** Cosine similarity in -1..1; 0 when either vector is degenerate. */
    fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in a.indices) {
            dot += a[i].toDouble() * b[i]
            normA += a[i].toDouble() * a[i]
            normB += b[i].toDouble() * b[i]
        }
        if (normA <= 0.0 || normB <= 0.0) return 0f
        return (dot / (sqrt(normA) * sqrt(normB))).toFloat()
    }
}
