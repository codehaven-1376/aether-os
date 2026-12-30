package com.aetheros.voice

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FbankTest {

    @Test
    fun oneSecondGivesExpectedFramesAndBins() {
        val audio = ShortArray(16_000) { i ->
            (sin(2.0 * PI * 220.0 * i / 16_000) * 12_000).toInt().toShort()
        }
        val features = Fbank.compute(audio)
        // 1 + (16000 - 400) / 160 = 98 frames (snip-edges).
        assertEquals(98, features.size)
        assertEquals(Fbank.NUM_MEL_BINS, features[0].size)
        // CMN: each dimension's mean over time is ~0.
        for (mel in 0 until Fbank.NUM_MEL_BINS) {
            var mean = 0f
            for (frame in features) mean += frame[mel]
            mean /= features.size
            assertTrue("mel $mel mean $mean", kotlin.math.abs(mean) < 0.001f)
        }
    }

    @Test
    fun shortAudioGivesNoFeatures() {
        assertEquals(0, Fbank.compute(ShortArray(100)).size)
    }

    @Test
    fun cosineBasics() {
        assertEquals(1f, Fbank.cosine(floatArrayOf(1f, 2f), floatArrayOf(2f, 4f)), 0.001f)
        assertEquals(0f, Fbank.cosine(floatArrayOf(1f, 0f), floatArrayOf(0f, 1f)), 0.001f)
        assertEquals(0f, Fbank.cosine(FloatArray(0), FloatArray(0)), 0.001f)
    }
}
