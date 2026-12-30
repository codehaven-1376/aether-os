package com.aetheros.jnillm

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Download/load state of the local VLM, for honest chat/voice replies. */
enum class VlmState {
    /** Native lib missing (unsupported ABI) — judge cannot run here. */
    UNAVAILABLE,

    /** Model files not on device yet; download not started or failed. */
    NOT_DOWNLOADED,

    /** Download in progress in the background. */
    DOWNLOADING,

    /** Files present and size-verified; load on next judge call. */
    DOWNLOADED,

    /** Loaded in RAM and ready to judge/describe. */
    READY,

    /** Last download/load attempt failed; retried on next need. */
    FAILED,
}

/**
 * Owns the SmolVLM-256M-Instruct GGUF pair: download on first need into
 * filesDir/models with exact-size verification, .part temp + rename,
 * retry on next need after any failure. Nothing is faked: until both
 * files are present at their exact release sizes, [state] never claims
 * READY.
 *
 * Model (verified 2026-12-30, HEAD checked):
 * ggml-org/SmolVLM-256M-Instruct-GGUF on HuggingFace, Q8_0.
 * One-heavy-model rule: the VLM is the heavy resident while loaded;
 * [free] releases it after the task/idle so RAM returns to the phone.
 */
class VlmModelManager(context: Context) {

    private val appContext: Context = context.applicationContext
    private val modelDir = File(appContext.filesDir, "models")
    private val modelFile = File(modelDir, MODEL_FILE_NAME)
    private val mmprojFile = File(modelDir, MMPROJ_FILE_NAME)
    private val mutex = Mutex()
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    var state: VlmState = computeInitialState()
        private set

    /** 0..100 while DOWNLOADING, else -1. */
    @Volatile
    var downloadProgressPercent: Int = -1
        private set

    private fun computeInitialState(): VlmState = when {
        !VlmBridge.isNativeAvailable -> VlmState.UNAVAILABLE
        filesReady() -> VlmState.DOWNLOADED
        else -> VlmState.NOT_DOWNLOADED
    }

    fun filesReady(): Boolean =
        modelFile.isFile && modelFile.length() == MODEL_SIZE_BYTES &&
            mmprojFile.isFile && mmprojFile.length() == MMPROJ_SIZE_BYTES

    val isReady: Boolean get() = state == VlmState.READY && VlmBridge.isLoaded

    /**
     * Start the download in the background if needed. Safe to call on
     * every command: a ready/downloading model returns immediately.
     */
    fun ensureInBackground() {
        if (!VlmBridge.isNativeAvailable) {
            state = VlmState.UNAVAILABLE
            return
        }
        if (filesReady() || state == VlmState.DOWNLOADING) return
        state = VlmState.DOWNLOADING
        backgroundScope.launch {
            val error = ensureDownloaded()
            state = if (error == null) VlmState.DOWNLOADED else VlmState.FAILED
        }
    }

    /**
     * Make the judge ready: download if needed, then load. Returns true
     * only when the model is actually loaded and can answer. Used on the
     * judge path when the user can wait; the background path is
     * [ensureInBackground] + [loadIfDownloaded].
     */
    suspend fun ensureReady(): Boolean {
        if (!VlmBridge.isNativeAvailable) {
            state = VlmState.UNAVAILABLE
            return false
        }
        if (isReady) return true
        if (!filesReady()) {
            state = VlmState.DOWNLOADING
            val error = ensureDownloaded()
            if (error != null) {
                state = VlmState.FAILED
                return false
            }
        }
        return loadIfDownloaded()
    }

    /** Load from disk when files are present; never downloads. */
    suspend fun loadIfDownloaded(): Boolean {
        if (!VlmBridge.isNativeAvailable) {
            state = VlmState.UNAVAILABLE
            return false
        }
        if (isReady) return true
        if (!filesReady()) {
            if (state != VlmState.DOWNLOADING) state = VlmState.NOT_DOWNLOADED
            return false
        }
        val ok = VlmBridge.loadModel(modelFile.absolutePath, mmprojFile.absolutePath)
        state = if (ok) VlmState.READY else VlmState.FAILED
        return ok
    }

    /** Free the resident model (RAM back to the phone). Files stay. */
    suspend fun free() {
        VlmBridge.free()
        if (state == VlmState.READY) state = VlmState.DOWNLOADED
    }

    /** Download both files; null on success, honest error otherwise. */
    suspend fun ensureDownloaded(): String? = mutex.withLock {
        if (filesReady()) return@withLock null
        withContext(Dispatchers.IO) {
            try {
                modelDir.mkdirs()
                downloadOne(MODEL_FILE_NAME, MODEL_SIZE_BYTES, modelFile)
                    ?.let { return@withContext it }
                downloadOne(MMPROJ_FILE_NAME, MMPROJ_SIZE_BYTES, mmprojFile)
                    ?.let { return@withContext it }
                downloadProgressPercent = 100
                if (filesReady()) null else "VLM model files incomplete, will retry"
            } catch (e: Exception) {
                "VLM download failed: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                if (state != VlmState.DOWNLOADING) downloadProgressPercent = -1
            }
        }
    }

    private fun downloadOne(fileName: String, expectedBytes: Long, dest: File): String? {
        if (dest.isFile && dest.length() == expectedBytes) return null
        val tmp = File(modelDir, "$fileName.part")
        val connection = (URL(BASE_URL + fileName).openConnection() as HttpURLConnection).apply {
            connectTimeout = 30_000
            readTimeout = 120_000
            instanceFollowRedirects = true
        }
        try {
            if (connection.responseCode !in 200..299) {
                return "VLM download failed (HTTP ${connection.responseCode})"
            }
            connection.inputStream.use { input ->
                tmp.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var copied = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        copied += read
                        downloadProgressPercent =
                            ((copied * 100) / expectedBytes).toInt().coerceIn(0, 100)
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
        if (tmp.length() != expectedBytes) {
            tmp.delete()
            return "VLM download incomplete, will retry"
        }
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
        return if (dest.isFile && dest.length() == expectedBytes) {
            null
        } else {
            "VLM model file could not be saved"
        }
    }

    companion object {
        const val MODEL_FILE_NAME = "SmolVLM-256M-Instruct-Q8_0.gguf"
        const val MMPROJ_FILE_NAME = "mmproj-SmolVLM-256M-Instruct-Q8_0.gguf"
        const val MODEL_SIZE_BYTES = 175_054_528L
        const val MMPROJ_SIZE_BYTES = 103_769_856L
        const val BASE_URL =
            "https://huggingface.co/ggml-org/SmolVLM-256M-Instruct-GGUF/resolve/main/"
    }
}

/** Parsed judge verdict. [approve] false always blocks the action. */
data class JudgeVerdict(val approve: Boolean, val reason: String)

/**
 * Strict judge-reply parser, pure Kotlin and unit-tested. The VLM is
 * prompted for ONLY {"approve":true/false,"reason":"..."}. Anything
 * unparseable is a rejection, never an approval: without a clear AI
 * yes, the agent does not act.
 */
object JudgeVerdictParser {

    fun parse(raw: String?): JudgeVerdict {
        if (raw.isNullOrBlank()) {
            return JudgeVerdict(false, "AI judge ne jawab nahi diya")
        }
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) {
            return JudgeVerdict(false, "AI judge ka jawab samajh nahi aya")
        }
        val json = raw.substring(start, end + 1)
        val approve = when {
            Regex(""""approve"\s*:\s*true""").containsMatchIn(json) -> true
            Regex(""""approve"\s*:\s*false""").containsMatchIn(json) -> false
            else -> return JudgeVerdict(false, "AI judge ka jawab samajh nahi aya")
        }
        val reason = Regex(""""reason"\s*:\s*"((?:[^"\\]|\\.)*)"""")
            .find(json)?.groupValues?.get(1)
            ?.replace("\\\"", "\"")
            ?.replace("\\n", " ")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: if (approve) "AI judge ne approve kiya" else "AI judge ne mana kiya"
        return JudgeVerdict(approve, reason)
    }
}
