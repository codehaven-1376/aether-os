package com.aetheros.jnillm

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Bridge to libaether_vlm.so: SmolVLM-256M-Instruct GGUF on llama.cpp +
 * libmtmd (pinned b6500). The on-device AI judge and screen describer.
 *
 * The native lib exists only on arm64-v8a / x86_64. On any other ABI, or
 * if loading fails for any reason, [isNativeAvailable] is false and every
 * call returns null/false honestly — the router then follows its
 * no-VLM rules instead of acting blind.
 *
 * One heavy model resident: [loadModel] replaces any previous model,
 * [free] releases it, and all inference is serialised on one mutex.
 */
object VlmBridge {

    val isNativeAvailable: Boolean = try {
        System.loadLibrary("aether_vlm")
        true
    } catch (t: Throwable) {
        false
    }

    private val mutex = Mutex()

    @Volatile
    private var loaded: Boolean = false

    val isLoaded: Boolean get() = loaded && isNativeAvailable

    private external fun nativeLoadModel(modelPath: String, mmprojPath: String): Boolean
    private external fun nativeDescribe(
        rgb: ByteArray,
        width: Int,
        height: Int,
        prompt: String,
        maxTokens: Int,
    ): String?
    private external fun nativeGenerate(prompt: String, maxTokens: Int): String?
    private external fun nativeFree()

    /** Load (or replace) the VLM. False when native/model load fails. */
    suspend fun loadModel(modelPath: String, mmprojPath: String): Boolean {
        if (!isNativeAvailable) return false
        return mutex.withLock {
            withContext(Dispatchers.Default) {
                val ok = try {
                    nativeLoadModel(modelPath, mmprojPath)
                } catch (t: Throwable) {
                    false
                }
                loaded = ok
                ok
            }
        }
    }

    /**
     * Ask the VLM about [bitmap]. The screenshot is downscaled to at most
     * [MAX_SIDE] px on its long side and converted to raw RGB in memory —
     * it never leaves the phone. Null when unavailable or on any failure.
     */
    suspend fun describe(bitmap: Bitmap, prompt: String, maxTokens: Int = 160): String? {
        if (!isLoaded) return null
        return mutex.withLock {
            withContext(Dispatchers.Default) {
                try {
                    val scaled = downscale(bitmap)
                    val width = scaled.width
                    val height = scaled.height
                    val rgb = toRgbBytes(scaled)
                    if (scaled !== bitmap) scaled.recycle()
                    nativeDescribe(rgb, width, height, prompt, maxTokens)
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                } catch (t: Throwable) {
                    null
                }
            }
        }
    }

    /**
     * Text-only generation: the Tier-1 machine-format judge. The screen
     * arrives as a ScenePacket text rendering, so no screenshot is
     * taken and the vision tower never runs. Null when unavailable.
     */
    suspend fun generateText(prompt: String, maxTokens: Int = 40): String? {
        if (!isLoaded) return null
        return mutex.withLock {
            withContext(Dispatchers.Default) {
                try {
                    nativeGenerate(prompt, maxTokens)
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                } catch (t: Throwable) {
                    null
                }
            }
        }
    }

    /** Release the model (one-heavy-model RAM rule: free after the task). */
    suspend fun free() {
        if (!isNativeAvailable) return
        mutex.withLock {
            withContext(Dispatchers.Default) {
                try {
                    nativeFree()
                } catch (t: Throwable) {
                    // Native side already guards; nothing useful to do.
                }
                loaded = false
            }
        }
    }

    private fun downscale(bitmap: Bitmap): Bitmap {
        val longSide = maxOf(bitmap.width, bitmap.height)
        if (longSide <= MAX_SIDE) return bitmap
        val scale = MAX_SIDE.toFloat() / longSide
        val w = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val h = (bitmap.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, w, h, true)
    }

    private fun toRgbBytes(bitmap: Bitmap): ByteArray {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val out = ByteArrayOutputStream(pixels.size * 3)
        for (pixel in pixels) {
            out.write((pixel shr 16) and 0xFF)
            out.write((pixel shr 8) and 0xFF)
            out.write(pixel and 0xFF)
        }
        return out.toByteArray()
    }

    private const val MAX_SIDE = 768
}
