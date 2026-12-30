package com.aetheros.voice

import kotlinx.coroutines.withTimeoutOrNull

/** Possible outcomes of a [VoiceGate] evaluation. Only [ALLOWED] may execute. */
enum class VoiceGateOutcome {
    ALLOWED,
    BLOCKED_NOT_OWNER,
    BLOCKED_REPLAY,
    BLOCKED_LOW_CONFIDENCE,
    NEEDS_CONFIRMATION,
}

/** Full record of one gate evaluation, suitable for audit logging. */
data class VoiceGateDecision(
    val outcome: VoiceGateOutcome,
    val intent: IntentGuess,
    val speaker: SpeakerResult,
    val detail: String,
)

/**
 * Two-stage voice command gate.
 *
 * Stage 1 (~300 ms, while the user is still speaking): [prefetchIntent] maps
 * the partial transcript to a likely intent via [IntentPrefetch] so callers
 * can prefetch/pre-warm. A stage-1 guess never authorises anything.
 *
 * Stage 2 (~1.2 s budget, once the utterance is complete): [evaluate] runs
 * speaker verification and the replay check before any command may run.
 * Verification is capped at [VERIFICATION_TIMEOUT_MS]; a timeout fails closed
 * as BLOCKED_NOT_OWNER. Destructive intents (delete / pay / send) always
 * return NEEDS_CONFIRMATION, even for the verified owner — the caller must
 * obtain an explicit confirmation and only then execute.
 *
 * Decision order (first match wins):
 *  1. speaker is not the verified owner  -> BLOCKED_NOT_OWNER
 *  2. destructive intent                 -> NEEDS_CONFIRMATION
 *  3. audio looks like a replay          -> BLOCKED_REPLAY
 *  4. intent confidence too low          -> BLOCKED_LOW_CONFIDENCE
 *  5. otherwise                          -> ALLOWED
 *
 * With the default [UnavailableSpeakerVerifier] every evaluation is blocked
 * at step 1: until the ECAPA voiceprint model is bundled, no voice command
 * can execute. That is deliberate fail-closed behaviour, not a bug.
 */
class VoiceGate(
    private val prefetch: IntentPrefetch = KeywordIntentPrefetch(),
    private val verifier: SpeakerVerifier = UnavailableSpeakerVerifier(),
    private val spoof: ReplaySpoofChecker = EnergyReplaySpoofChecker(),
) {

    /** Stage 1: fast intent guess from a partial transcript. */
    fun prefetchIntent(partial: String): IntentGuess = prefetch.prefetch(partial)

    /** Stage 2: full verification of a completed utterance. */
    suspend fun evaluate(
        transcript: String,
        audio: ShortArray,
        sampleRate: Int = 16000,
    ): VoiceGateDecision {
        val intent = prefetch.prefetch(transcript)

        val speaker = withTimeoutOrNull(VERIFICATION_TIMEOUT_MS) {
            verifier.verify(audio, sampleRate)
        } ?: SpeakerResult(
            isOwner = false,
            score = 0f,
            detail = "Speaker verification timed out after ${VERIFICATION_TIMEOUT_MS}ms",
        )

        if (!speaker.isOwner) {
            return VoiceGateDecision(
                outcome = VoiceGateOutcome.BLOCKED_NOT_OWNER,
                intent = intent,
                speaker = speaker,
                detail = "Speaker not verified as owner: ${speaker.detail}",
            )
        }

        if (isDestructive(intent, transcript)) {
            return VoiceGateDecision(
                outcome = VoiceGateOutcome.NEEDS_CONFIRMATION,
                intent = intent,
                speaker = speaker,
                detail = "Destructive intent '${intent.intent}' requires explicit confirmation",
            )
        }

        if (spoof.isLikelyReplay(audio, sampleRate)) {
            return VoiceGateDecision(
                outcome = VoiceGateOutcome.BLOCKED_REPLAY,
                intent = intent,
                speaker = speaker,
                detail = "Audio flagged as likely replay/spoof",
            )
        }

        if (intent.confidence < MIN_INTENT_CONFIDENCE) {
            return VoiceGateDecision(
                outcome = VoiceGateOutcome.BLOCKED_LOW_CONFIDENCE,
                intent = intent,
                speaker = speaker,
                detail = "Intent '${intent.intent}' confidence ${intent.confidence} " +
                    "below $MIN_INTENT_CONFIDENCE",
            )
        }

        return VoiceGateDecision(
            outcome = VoiceGateOutcome.ALLOWED,
            intent = intent,
            speaker = speaker,
            detail = "Owner verified, intent '${intent.intent}' allowed",
        )
    }

    private fun isDestructive(intent: IntentGuess, transcript: String): Boolean {
        if (intent.intent in DESTRUCTIVE_INTENTS) return true
        // Belt and braces: scan the raw transcript too, in case a destructive
        // verb was spoken but a benign keyword won the intent guess.
        val normalized = transcript.lowercase()
        return DESTRUCTIVE_WORDS.any { word ->
            Regex("(?<![\\p{L}\\p{N}])${Regex.escape(word)}(?![\\p{L}\\p{N}])")
                .containsMatchIn(normalized)
        }
    }

    companion object {
        /** Stage-2 verification budget in milliseconds. */
        const val VERIFICATION_TIMEOUT_MS = 1_200L

        /** Minimum stage-1 confidence required to execute a command. */
        const val MIN_INTENT_CONFIDENCE = 0.4f

        val DESTRUCTIVE_INTENTS: Set<String> = setOf("delete", "pay", "send")

        private val DESTRUCTIVE_WORDS: List<String> = listOf(
            "delete", "mitao", "hatao", "pay", "payment", "ada karo",
            "send", "bhejo", "مٹاؤ", "بھیجو",
        )
    }
}
