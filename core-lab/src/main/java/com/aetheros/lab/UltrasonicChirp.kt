package com.aetheros.lab

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Generates and plays a near-ultrasonic frequency sweep (chirp).
 *
 * Honesty note: many phone speakers/microphones roll off sharply above
 * 18 kHz, and some audio paths filter it out completely. Playing a chirp
 * proves nothing about audibility, echo detection or ranging accuracy —
 * that requires a loopback test on the specific device (see
 * [CapabilityProbe]). No ranging accuracy is claimed here.
 */
class UltrasonicChirp {

    /**
     * Linear sweep from [startHz] to [endHz] over [durationMs], 16-bit PCM
     * mono samples at [sampleRate]. A Hann envelope avoids click transients
     * at the ends. Phase is integrated sample-by-sample so the instantaneous
     * frequency really does sweep linearly.
     */
    fun generateChirp(
        sampleRate: Int = 48000,
        startHz: Int = 18000,
        endHz: Int = 22000,
        durationMs: Int = 200,
    ): ShortArray {
        require(sampleRate > 0) { "sampleRate must be positive" }
        require(durationMs > 0) { "durationMs must be positive" }
        require(startHz >= 0 && endHz >= 0) { "frequencies must be non-negative" }

        val sampleCount = sampleRate * durationMs / 1000
        val samples = ShortArray(sampleCount)
        var phase = 0.0
        for (i in 0 until sampleCount) {
            val fraction = if (sampleCount > 1) i.toDouble() / (sampleCount - 1) else 0.0
            val frequencyHz = startHz + (endHz - startHz) * fraction
            phase += 2.0 * PI * frequencyHz / sampleRate
            val envelope = 0.5 * (1.0 - cos(2.0 * PI * fraction))
            val value = sin(phase) * envelope * 0.9 * Short.MAX_VALUE
            samples[i] = value.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return samples
    }

    /**
     * Plays the default chirp (48 kHz, 18-22 kHz, 200 ms) via [AudioTrack]
     * in static mode and returns a human-readable status. The track is
     * released on a background thread after playback should have finished.
     */
    fun play(): String {
        val sampleRate = 48000
        val durationMs = 200
        val samples = generateChirp(
            sampleRate = sampleRate,
            startHz = 18000,
            endHz = 22000,
            durationMs = durationMs,
        )
        var track: AudioTrack? = null
        return try {
            val minBuffer = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            val bufferBytes = maxOf(minBuffer, samples.size * 2)
            track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()

            if (track.state != AudioTrack.STATE_INITIALIZED) {
                track.release()
                return "Failed to play chirp: AudioTrack did not initialise"
            }
            val written = track.write(samples, 0, samples.size)
            if (written < samples.size) {
                track.release()
                return "Failed to play chirp: only $written of ${samples.size} samples written"
            }
            track.play()

            val playingTrack = track
            Thread {
                try {
                    Thread.sleep(durationMs + 250L)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                } finally {
                    try {
                        playingTrack.stop()
                    } catch (e: IllegalStateException) {
                        // Already stopped; release below is what matters.
                    }
                    playingTrack.release()
                }
            }.apply {
                isDaemon = true
                start()
            }

            "Playing ${durationMs}ms chirp 18000-22000Hz at ${sampleRate}Hz " +
                "(device-dependent; speaker/mic response not verified, " +
                "no ranging accuracy claimed)"
        } catch (e: Exception) {
            try {
                track?.release()
            } catch (releaseError: Exception) {
                // Nothing useful to add; the original failure is reported.
            }
            "Failed to play chirp: ${e.javaClass.simpleName}: ${e.message}"
        }
    }
}
