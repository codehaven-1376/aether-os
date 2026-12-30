package com.aetheros.vision

import android.graphics.Bitmap

/**
 * L7 VLM slot: interface only, honestly unimplemented.
 *
 * Candidates for the real local model, in order of fit for the
 * one-heavy-model RAM rule (only one heavy model resident at a time,
 * small ONNX models <=600MB combined):
 *  - SmolVLM-256M / SmolVLM-500M: smallest, fastest, weakest grounding.
 *  - Qwen2.5-VL-3B Q4: strongest grounding, heavy resident, mmap swap.
 *
 * Until one ships through core-jni-llm, [UnavailableSmartEyeVlm]
 * returns null and callers fall back to L1-L6. No description is ever
 * fabricated. Screen analysis only: a future VLM must never be used
 * for face recognition or identification.
 */
interface SmartEyeVlm {
    /** Describe/answer about a screen bitmap, or null when unavailable. */
    suspend fun describe(bitmap: Bitmap, question: String): String?
}

/** Honest null implementation until a local VLM ships. */
object UnavailableSmartEyeVlm : SmartEyeVlm {
    override suspend fun describe(bitmap: Bitmap, question: String): String? = null
}
