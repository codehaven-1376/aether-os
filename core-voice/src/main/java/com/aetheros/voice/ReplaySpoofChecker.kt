package com.aetheros.voice

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Checks whether [audio] (PCM16 mono) looks like a replayed recording rather
 * than a live voice. Returns true when the audio is suspicious.
 */
interface ReplaySpoofChecker {
    fun isLikelyReplay(audio: ShortArray, sampleRate: Int): Boolean
}

/**
 * Heuristic placeholder implementation of [ReplaySpoofChecker] based purely on
 * signal energy/shape. It is intentionally conservative (low false-positive
 * rate on real speech) and only flags audio that is clearly not a live voice:
 *
 *  - empty or (near-)silent audio — nothing was actually spoken;
 *  - heavy clipping — a large share of samples pinned at full scale, typical
 *    of a loudspeaker held against the mic or a re-recorded file;
 *  - a constant/DC signal — non-zero mean with ~zero variance;
 *  - exactly repeating sample blocks — a looped recording; live speech never
 *    repeats a 1024-sample block bit-for-bit several times in a row, which is
 *    the "too-uniform energy" case this checker can detect reliably.
 *
 * This is NOT a trained anti-spoofing model. A real liveness/replay model
 * should replace it behind this same interface before voice commands are
 * trusted for anything sensitive.
 */
class EnergyReplaySpoofChecker : ReplaySpoofChecker {

    override fun isLikelyReplay(audio: ShortArray, sampleRate: Int): Boolean {
        if (audio.isEmpty()) return true

        var sumSquares = 0.0
        var sum = 0.0
        var clipped = 0
        for (sample in audio) {
            val value = sample.toDouble()
            sum += value
            sumSquares += value * value
            if (abs(sample.toInt()) >= CLIP_THRESHOLD) clipped++
        }

        val mean = sum / audio.size
        val rms = sqrt(sumSquares / audio.size)
        val variance = (sumSquares / audio.size) - mean * mean
        val stdDev = sqrt(if (variance > 0.0) variance else 0.0)

        // Silence: nothing spoken.
        if (rms < SILENCE_RMS_THRESHOLD) return true

        // Constant/DC signal: energy present but no variation at all.
        if (stdDev < DC_STDDEV_THRESHOLD) return true

        // Heavy clipping: too much of the signal pinned at full scale.
        if (clipped.toDouble() / audio.size > CLIP_RATIO_THRESHOLD) return true

        // Looped recording: identical consecutive blocks.
        if (hasRepeatingBlocks(audio)) return true

        return false
    }

    private fun hasRepeatingBlocks(audio: ShortArray): Boolean {
        if (audio.size < BLOCK_SIZE * MIN_REPEATED_BLOCKS) return false
        var repeats = 1
        var offset = BLOCK_SIZE
        while (offset + BLOCK_SIZE <= audio.size) {
            var identical = true
            for (i in 0 until BLOCK_SIZE) {
                if (audio[offset + i] != audio[offset - BLOCK_SIZE + i]) {
                    identical = false
                    break
                }
            }
            repeats = if (identical) repeats + 1 else 1
            if (repeats >= MIN_REPEATED_BLOCKS) return true
            offset += BLOCK_SIZE
        }
        return false
    }

    private companion object {
        /** RMS below this (on the PCM16 scale) counts as silence. */
        const val SILENCE_RMS_THRESHOLD = 30.0

        /** Standard deviation below this counts as a constant signal. */
        const val DC_STDDEV_THRESHOLD = 1.0

        /** |sample| at or above this counts as clipped. */
        const val CLIP_THRESHOLD = 32_760

        /** Fraction of clipped samples above which audio is suspicious. */
        const val CLIP_RATIO_THRESHOLD = 0.02

        const val BLOCK_SIZE = 1024
        const val MIN_REPEATED_BLOCKS = 3
    }
}
