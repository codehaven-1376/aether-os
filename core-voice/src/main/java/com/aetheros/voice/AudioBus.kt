package com.aetheros.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder

/**
 * One chunk of PCM16 mono audio travelling on an audio bus.
 *
 * [source] identifies which bus produced it (e.g. "mic"), [tsMs] is the
 * capture time in epoch milliseconds.
 */
data class AudioFrame(
    val samples: ShortArray,
    val sampleRate: Int,
    val source: String,
    val tsMs: Long,
) {
    // ShortArray needs content-based equality; the generated data-class
    // equals/hashCode would compare the array by reference.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioFrame) return false
        return sampleRate == other.sampleRate &&
            source == other.source &&
            tsMs == other.tsMs &&
            samples.contentEquals(other.samples)
    }

    override fun hashCode(): Int {
        var result = samples.contentHashCode()
        result = 31 * result + sampleRate
        result = 31 * result + source.hashCode()
        result = 31 * result + tsMs.hashCode()
        return result
    }
}

/**
 * A source of live audio frames. AETHER-OS plans two buses:
 *
 *  - Bus A (this module): the microphone, via [MicAudioBus].
 *  - Bus B (app layer, later): system/playback audio via
 *    AudioPlaybackCapture (API 29+, needs a MediaProjection consent token,
 *    which only the app layer can obtain). When playback capture is not
 *    available, the fallback chain is: (1) demux the audio track out of the
 *    media file being played with MediaExtractor (see [AudioDemuxer]) in the
 *    app layer, (2) microphone-only operation. Bus B is interface-only for
 *    now; nothing in this module pretends to capture playback audio.
 *
 * [start] returns an honest status string: it starts with "OK" when frames
 * will actually flow, otherwise it describes why capture could not start.
 * Frames are delivered on the bus's own capture thread.
 */
interface DualAudioBus {
    fun start(onFrame: (AudioFrame) -> Unit): String
    fun stop()
}

/**
 * Bus A: microphone capture at 16 kHz mono PCM16 via [AudioRecord] — the
 * format ASR and speaker verification expect.
 *
 * RECORD_AUDIO is assumed to have been granted by the app layer before
 * [start] is called; if it has not, or the recorder cannot initialise,
 * [start] returns an "ERROR: ..." status string instead of throwing.
 */
class MicAudioBus : DualAudioBus {

    @Volatile
    private var running = false

    @Volatile
    private var recorder: AudioRecord? = null

    @Volatile
    private var captureThread: Thread? = null

    @SuppressLint("MissingPermission") // App layer grants RECORD_AUDIO first.
    override fun start(onFrame: (AudioFrame) -> Unit): String {
        if (running) return "OK: microphone capture already running"

        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) {
            return "ERROR: AudioRecord.getMinBufferSize failed (code $minBuffer) " +
                "for ${SAMPLE_RATE}Hz mono PCM16"
        }
        val bufferSize = maxOf(minBuffer, FRAME_SAMPLES * 2 * 2)

        val audioRecord = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize,
            )
        } catch (e: SecurityException) {
            return "ERROR: RECORD_AUDIO permission not granted: ${e.message}"
        } catch (e: Exception) {
            return "ERROR: could not create AudioRecord: ${e.message}"
        }

        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
            audioRecord.release()
            return "ERROR: AudioRecord failed to initialise " +
                "(state=${audioRecord.state}); microphone may be unavailable or permission missing"
        }

        try {
            audioRecord.startRecording()
        } catch (e: Exception) {
            audioRecord.release()
            return "ERROR: AudioRecord.startRecording failed: ${e.message}"
        }
        if (audioRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            audioRecord.release()
            return "ERROR: AudioRecord did not enter recording state " +
                "(recordingState=${audioRecord.recordingState})"
        }

        recorder = audioRecord
        running = true
        captureThread = Thread({
            val buffer = ShortArray(FRAME_SAMPLES)
            while (running) {
                val read = try {
                    audioRecord.read(buffer, 0, buffer.size)
                } catch (e: Exception) {
                    break
                }
                if (read > 0) {
                    onFrame(
                        AudioFrame(
                            samples = buffer.copyOf(read),
                            sampleRate = SAMPLE_RATE,
                            source = SOURCE_MIC,
                            tsMs = System.currentTimeMillis(),
                        ),
                    )
                } else if (read < 0) {
                    break
                }
            }
        }, "aether-mic-audio-bus").apply {
            isDaemon = true
            start()
        }

        return "OK: microphone capture started (${SAMPLE_RATE}Hz mono PCM16)"
    }

    override fun stop() {
        running = false
        val audioRecord = recorder
        recorder = null
        if (audioRecord != null) {
            try {
                audioRecord.stop()
            } catch (e: Exception) {
                // Ignored: release() below frees the recorder either way.
            }
            audioRecord.release()
        }
        val thread = captureThread
        captureThread = null
        // Do not join ourselves if stop() was called from the frame callback.
        if (thread != null && thread !== Thread.currentThread()) {
            try {
                thread.join(STOP_JOIN_TIMEOUT_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    companion object {
        const val SAMPLE_RATE = 16000
        const val SOURCE_MIC = "mic"
        private const val FRAME_SAMPLES = 1024
        private const val STOP_JOIN_TIMEOUT_MS = 500L
    }
}
