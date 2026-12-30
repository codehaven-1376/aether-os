package com.aetheros.voice

/**
 * Result of a speaker-verification attempt.
 *
 * [isOwner] is the decision, [score] the underlying similarity in 0f..1f
 * (0f when no verification could be performed), and [detail] a human-readable
 * explanation suitable for logs / audit.
 */
data class SpeakerResult(
    val isOwner: Boolean,
    val score: Float,
    val detail: String,
)

/**
 * Stage-2 voiceprint verification: decides whether [audio] (PCM16 mono) was
 * spoken by the enrolled owner. Implementations must fail closed — any doubt,
 * missing model, or error means `isOwner = false`.
 */
interface SpeakerVerifier {
    suspend fun verify(audio: ShortArray, sampleRate: Int): SpeakerResult
}

/**
 * Honest interface-only implementation used until the ECAPA-TDNN voiceprint
 * model is bundled with the app. It never claims the speaker is the owner:
 * every attempt is rejected (fail-closed), so [VoiceGate] blocks all voice
 * commands rather than silently allowing unverified ones.
 */
class UnavailableSpeakerVerifier : SpeakerVerifier {
    override suspend fun verify(audio: ShortArray, sampleRate: Int): SpeakerResult =
        SpeakerResult(
            isOwner = false,
            score = 0f,
            detail = "ECAPA model not bundled yet",
        )
}
