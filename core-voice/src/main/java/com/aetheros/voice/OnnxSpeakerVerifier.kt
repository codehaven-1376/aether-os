package com.aetheros.voice

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Real speaker verification: 3D-Speaker CAM++ (zh/en, 16 kHz) ONNX model
 * from the sherpa-onnx release, run with ONNX Runtime Android.
 *
 * The model (~27 MB) is downloaded once on first use into filesDir and
 * size-checked against the exact release asset size before it is trusted;
 * a partial or wrong-size file is discarded and retried next call. Nothing
 * is faked: until the model is present and the owner has enrolled, every
 * verification fails closed.
 *
 * Enrollment stores only the owner's embedding vector on device. Verify
 * compares a fresh embedding by cosine similarity against
 * [VERIFY_THRESHOLD] (CAM++ same-speaker scores sit well above this,
 * different-speaker well below; chosen fail-closed-leaning).
 */
class OnnxSpeakerVerifier(context: Context) : SpeakerVerifier {

    private val appContext: Context = context.applicationContext
    private val modelDir = File(appContext.filesDir, "models")
    private val modelFile = File(modelDir, MODEL_FILE_NAME)
    private val enrollmentFile = File(appContext.filesDir, "speaker_embedding.bin")

    @Volatile
    private var session: OrtSession? = null

    fun isModelReady(): Boolean =
        modelFile.isFile && modelFile.length() == MODEL_SIZE_BYTES

    fun isEnrolled(): Boolean = enrollmentFile.isFile && enrollmentFile.length() > 0

    /**
     * Downloads the model if needed. Returns null on success, else an
     * honest error string. Safe to call before every voice call: a ready
     * model returns immediately.
     */
    suspend fun ensureModel(): String? = withContext(Dispatchers.IO) {
        if (isModelReady()) return@withContext null
        try {
            modelDir.mkdirs()
            val tmp = File(modelDir, "$MODEL_FILE_NAME.part")
            val connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 30_000
                readTimeout = 120_000
                instanceFollowRedirects = true
            }
            try {
                if (connection.responseCode !in 200..299) {
                    return@withContext "Model download failed (HTTP ${connection.responseCode})"
                }
                connection.inputStream.use { input ->
                    tmp.outputStream().use { output -> input.copyTo(output) }
                }
            } finally {
                connection.disconnect()
            }
            if (tmp.length() != MODEL_SIZE_BYTES) {
                tmp.delete()
                return@withContext "Model download incomplete, will retry"
            }
            if (!tmp.renameTo(modelFile)) {
                tmp.copyTo(modelFile, overwrite = true)
                tmp.delete()
            }
            if (isModelReady()) null else "Model file could not be saved"
        } catch (e: Exception) {
            "Model download failed: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    /** Computes the speaker embedding for [audio], or null on any failure. */
    suspend fun embedding(audio: ShortArray, sampleRate: Int): FloatArray? =
        withContext(Dispatchers.Default) {
            if (sampleRate != Fbank.SAMPLE_RATE) return@withContext null
            if (!isModelReady()) return@withContext null
            val features = Fbank.compute(audio)
            if (features.size < MIN_FRAMES) return@withContext null
            try {
                val env = OrtEnvironment.getEnvironment()
                val ortSession = session ?: synchronized(this@OnnxSpeakerVerifier) {
                    session ?: env.createSession(
                        modelFile.absolutePath,
                        OrtSession.SessionOptions(),
                    ).also { session = it }
                }
                val flat = FloatArray(features.size * Fbank.NUM_MEL_BINS)
                features.forEachIndexed { index, frame ->
                    frame.copyInto(flat, index * Fbank.NUM_MEL_BINS)
                }
                val inputName = ortSession.inputNames.first()
                OnnxTensor.createTensor(
                    env,
                    FloatBuffer.wrap(flat),
                    longArrayOf(1, features.size.toLong(), Fbank.NUM_MEL_BINS.toLong()),
                ).use { tensor ->
                    ortSession.run(mapOf(inputName to tensor)).use { result ->
                        val value = result[0].value
                        when (value) {
                            is Array<*> -> (value.firstOrNull() as? FloatArray)
                                ?.copyOf()
                            is FloatArray -> value.copyOf()
                            else -> null
                        }
                    }
                }
            } catch (e: Exception) {
                null
            }
        }

    /**
     * Enrolls the owner from one utterance. Returns the result; on success
     * the embedding replaces any previous enrollment.
     */
    suspend fun enroll(audio: ShortArray, sampleRate: Int = Fbank.SAMPLE_RATE): SpeakerResult {
        val vector = embedding(audio, sampleRate)
            ?: return SpeakerResult(
                isOwner = false,
                score = 0f,
                detail = if (isModelReady()) {
                    "Enrollment audio too short or unusable"
                } else {
                    "Speaker model not downloaded yet"
                },
            )
        return withContext(Dispatchers.IO) {
            try {
                val buffer = ByteBuffer.allocate(vector.size * 4)
                    .order(ByteOrder.LITTLE_ENDIAN)
                vector.forEach { buffer.putFloat(it) }
                enrollmentFile.writeBytes(buffer.array())
                SpeakerResult(true, 1f, "Owner enrolled (${vector.size}-dim embedding)")
            } catch (e: Exception) {
                SpeakerResult(false, 0f, "Enrollment could not be saved: ${e.message}")
            }
        }
    }

    override suspend fun verify(audio: ShortArray, sampleRate: Int): SpeakerResult {
        if (!isModelReady()) {
            return SpeakerResult(false, 0f, "Speaker model not downloaded yet")
        }
        val enrolled = loadEnrollment()
            ?: return SpeakerResult(false, 0f, "Owner not enrolled yet")
        val vector = embedding(audio, sampleRate)
            ?: return SpeakerResult(false, 0f, "Audio too short or unusable")
        val score = Fbank.cosine(enrolled, vector)
        return SpeakerResult(
            isOwner = score >= VERIFY_THRESHOLD,
            score = score,
            detail = "CAM++ cosine $score (threshold $VERIFY_THRESHOLD)",
        )
    }

    private fun loadEnrollment(): FloatArray? = try {
        if (!isEnrolled()) {
            null
        } else {
            val bytes = enrollmentFile.readBytes()
            if (bytes.size % 4 != 0 || bytes.isEmpty()) {
                null
            } else {
                val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                FloatArray(bytes.size / 4) { buffer.getFloat(it * 4) }
            }
        }
    } catch (e: Exception) {
        null
    }

    companion object {
        const val MODEL_FILE_NAME =
            "3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx"

        // sherpa-onnx release asset (tag spelling is upstream's own).
        // Verified 2026-12-30: HTTP 200, exact size below.
        const val MODEL_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/" +
                "speaker-recongition-models/$MODEL_FILE_NAME"
        const val MODEL_SIZE_BYTES = 28_281_165L

        /** Cosine threshold for owner acceptance. Fail-closed-leaning. */
        const val VERIFY_THRESHOLD = 0.55f

        /** ~1 s of speech minimum before an embedding is trusted. */
        const val MIN_FRAMES = 100
    }
}
