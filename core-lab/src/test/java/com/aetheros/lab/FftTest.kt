package com.aetheros.lab

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FftTest {

    @Test
    fun peakFrequency_finds440HzSine() {
        val sampleRate = 8000.0
        val samples = DoubleArray(1024) { i ->
            sin(2.0 * PI * 440.0 * i / sampleRate)
        }
        val peak = Fft.peakFrequency(samples, sampleRate)
        // Bin width is 8000/1024 = 7.8125 Hz, so allow one bin of slack.
        assertEquals(440.0, peak, 8.0)
    }

    @Test
    fun magnitudeSpectrum_padsNonPowerOfTwo() {
        val samples = DoubleArray(1000) { i ->
            sin(2.0 * PI * 440.0 * i / 8000.0)
        }
        val spectrum = Fft.magnitudeSpectrum(samples)
        // Padded to 1024 -> 513 bins (0..512).
        assertEquals(513, spectrum.size)
        assertTrue(spectrum.max() > 0.0)
    }

    @Test
    fun peakFrequency_emptyAndSilentInputIsZero() {
        assertEquals(0.0, Fft.peakFrequency(DoubleArray(0), 8000.0), 0.0)
        assertEquals(0.0, Fft.peakFrequency(DoubleArray(256), 8000.0), 0.0)
    }
}
