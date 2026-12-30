package com.aetheros.vision

/**
 * Tiered judge: exact actions in milliseconds, pixels only when needed.
 *
 * The owner insight: sending full visuals as machine format makes the
 * judge exact and fast; a pixel VLM on every action is seconds of
 * vision encoding to re-derive what the eye already knows as data.
 *
 *  Tier 0 deterministic (milliseconds, no model): exact-label tree
 *         tap, a screen already known from a past verified action, or
 *         grounding score >= 0.9 with margin. Act immediately.
 *  Tier 1 machine-format judge (default): the [ScenePacket] text
 *         rendering + intended action go to the local model in
 *         text-only mode, strict JSON verdict, ~40 tokens out. No
 *         screenshot, no vision tower.
 *  Tier 2 pixel machine format (rare): Tier 1 rejected/unsure, or
 *         the packet has too few elements to judge from
 *         (canvas/game/image screen). The eye watches every pixel,
 *         zooms into detail, and sends a PixelPacket (palette /
 *         regions / salient tiles / delta) as text — the exact image
 *         is never given to the AI. Only if still unsure do small
 *         zoom crops (<=256px, max 3) go to the vision model.
 *
 * Safety order is unchanged and sits outside this policy: protected
 * and destructive checks run before any tier, and the reflex gates run
 * after approval. No tier can approve a protected/destructive action.
 * Pure Kotlin, unit-tested.
 */
enum class JudgeTier {
    /** Deterministic exact: act now, no model. */
    TIER0_EXACT,
    /** ScenePacket text to the local model, text-only verdict. */
    TIER1_PACKET,
    /** PixelPacket text judge; zoom crops only if still unsure. */
    TIER2_PIXEL,
    /** Model not ready, high-confidence reversible: proceed as before. */
    NOT_READY_PROCEED,
    /** Model not ready, not high-confidence: ask, never act blind. */
    NOT_READY_ASK,
}

data class JudgeContext(
    /** Tree label exactly equals what the user asked to tap. */
    val exactLabel: Boolean = false,
    /** Grounding score 0..1 (0 when not a grounded tap). */
    val groundingScore: Float = 0f,
    /** Gap between best and second grounding candidate. */
    val groundingMargin: Float = 1f,
    /** Screen hash seen before with a verified successful action. */
    val knownScreen: Boolean = false,
    /** Elements in the current packet; too few means pixel territory. */
    val elementCount: Int = 0,
    val modelReady: Boolean = false,
    /** Existing no-model rule: high-confidence reversible may proceed. */
    val highConfidence: Boolean = false,
)

object JudgeTierPolicy {

    const val TIER0_MIN_SCORE = 0.9f
    const val TIER0_MIN_MARGIN = 0.05f
    /** Below this many elements the packet cannot carry the scene. */
    const val MIN_PACKET_ELEMENTS = 3

    fun decide(context: JudgeContext): JudgeTier {
        if (isTier0(context)) return JudgeTier.TIER0_EXACT
        if (!context.modelReady) {
            return if (context.highConfidence) {
                JudgeTier.NOT_READY_PROCEED
            } else {
                JudgeTier.NOT_READY_ASK
            }
        }
        if (context.elementCount < MIN_PACKET_ELEMENTS) {
            return JudgeTier.TIER2_PIXEL
        }
        return JudgeTier.TIER1_PACKET
    }

    fun isTier0(context: JudgeContext): Boolean =
        context.exactLabel ||
            context.knownScreen ||
            (context.groundingScore >= TIER0_MIN_SCORE &&
                context.groundingMargin >= TIER0_MIN_MARGIN)

    /**
     * After Tier 1: approval acts; rejection or an unparseable verdict
     * escalates to pixels instead of silently blocking — the packet may
     * have missed what the eye can see.
     */
    fun afterTier1(approved: Boolean): JudgeTier? =
        if (approved) null else JudgeTier.TIER2_PIXEL
}
