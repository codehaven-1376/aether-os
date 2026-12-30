package com.aetheros.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UltrasonicChirpTest {

    @Test
    fun generateChirp_defaultLength() {
        val chirp = UltrasonicChirp().generateChirp()
        // 48000 Hz * 200 ms = 9600 samples.
        assertEquals(9600, chirp.size)
    }

    @Test
    fun generateChirp_customLengthAndNonSilent() {
        val chirp = UltrasonicChirp().generateChirp(
            sampleRate = 44100,
            startHz = 18000,
            endHz = 20000,
            durationMs = 100,
        )
        assertEquals(4410, chirp.size)
        assertTrue(chirp.any { it.toInt() != 0 })
    }
}
