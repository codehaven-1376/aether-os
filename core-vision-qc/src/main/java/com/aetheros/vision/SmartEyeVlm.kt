package com.aetheros.vision

import android.content.Context
import android.graphics.Bitmap
import com.aetheros.jnillm.VlmBridge
import com.aetheros.jnillm.VlmModelManager
import com.aetheros.jnillm.VlmState

/**
 * L7 VLM: the real local model — SmolVLM-256M-Instruct Q8_0 GGUF
 * (175,054,528 bytes) + mmproj (103,769,856 bytes) on llama.cpp/libmtmd
 * through core-jni-llm. Downloaded on first need, exact-size verified,
 * loaded on demand, freed after the task (one-heavy-model RAM rule).
 *
 * This is the on-device AI judge: without a local model the agent can
 * do wrong things, so tap/scroll actions are approved here first when
 * the model is ready. Screen analysis only: never face recognition or
 * identification of people, never living-being generation.
 */
interface SmartEyeVlm {
    /** Describe/answer about a screen bitmap, or null when unavailable. */
    suspend fun describe(bitmap: Bitmap, question: String): String?

    /**
     * Text-only generation for the Tier-1 machine-format judge: the
     * screen is a ScenePacket rendering, no pixels involved.
     */
    suspend fun generateText(prompt: String, maxTokens: Int = 40): String? = null
}

/** Honest null implementation for tests / unsupported ABIs. */
object UnavailableSmartEyeVlm : SmartEyeVlm {
    override suspend fun describe(bitmap: Bitmap, question: String): String? = null
}

/**
 * Real implementation backed by [VlmModelManager] + [VlmBridge].
 * [describe] loads the model if its files are already downloaded;
 * it never blocks on a 279 MB download mid-question — that runs via
 * [VlmModelManager.ensureInBackground] and until then this returns
 * null honestly.
 */
class LocalSmartEyeVlm(context: Context) : SmartEyeVlm {

    val manager: VlmModelManager = VlmModelManager(context)

    val state: VlmState get() = manager.state

    override suspend fun describe(bitmap: Bitmap, question: String): String? {
        if (!manager.loadIfDownloaded()) {
            manager.ensureInBackground()
            return null
        }
        return VlmBridge.describe(bitmap, withHalalGuard(question))
    }

    override suspend fun generateText(prompt: String, maxTokens: Int): String? {
        if (!manager.loadIfDownloaded()) {
            manager.ensureInBackground()
            return null
        }
        return VlmBridge.generateText(withHalalGuard(prompt), maxTokens)
    }

    companion object {
        /**
         * Every VLM prompt carries the guard: describe the screen UI
         * only, never identify people. Kept in one place so judge and
         * describe paths cannot drift apart.
         */
        fun withHalalGuard(question: String): String =
            "You are looking at a phone screen. Answer about the screen " +
                "UI only. Never identify or describe people. " + question
    }
}
