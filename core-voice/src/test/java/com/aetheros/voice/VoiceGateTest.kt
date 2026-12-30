package com.aetheros.voice

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceGateTest {

    /** Fake verifier that always confirms the owner. */
    private class OwnerVerifier : SpeakerVerifier {
        override suspend fun verify(audio: ShortArray, sampleRate: Int): SpeakerResult =
            SpeakerResult(isOwner = true, score = 0.97f, detail = "fake owner match")
    }

    /** Varied, non-silent, non-clipping, non-repeating pseudo-speech audio. */
    private fun speechLikeAudio(): ShortArray =
        ShortArray(16000) { i -> (((i * 37) % 2000) - 1000).toShort() }

    @Test
    fun `blocked when verifier unavailable`() = runBlocking {
        // Default gate: UnavailableSpeakerVerifier fails closed.
        val decision = VoiceGate().evaluate("settings kholo", speechLikeAudio())
        assertEquals(VoiceGateOutcome.BLOCKED_NOT_OWNER, decision.outcome)
        assertEquals(false, decision.speaker.isOwner)
    }

    @Test
    fun `owner with benign intent is allowed`() = runBlocking {
        val gate = VoiceGate(verifier = OwnerVerifier())
        val decision = gate.evaluate("settings kholo", speechLikeAudio())
        assertEquals(VoiceGateOutcome.ALLOWED, decision.outcome)
        assertEquals("open", decision.intent.intent)
    }

    @Test
    fun `destructive intent needs confirmation even for owner`() = runBlocking {
        val gate = VoiceGate(verifier = OwnerVerifier())

        assertEquals(
            VoiceGateOutcome.NEEDS_CONFIRMATION,
            gate.evaluate("ye file delete karo", speechLikeAudio()).outcome,
        )
        assertEquals(
            VoiceGateOutcome.NEEDS_CONFIRMATION,
            gate.evaluate("payment kar do", speechLikeAudio()).outcome,
        )
        assertEquals(
            VoiceGateOutcome.NEEDS_CONFIRMATION,
            gate.evaluate("message bhejo", speechLikeAudio()).outcome,
        )
    }

    @Test
    fun `silent audio is blocked as replay for owner`() = runBlocking {
        val gate = VoiceGate(verifier = OwnerVerifier())
        val decision = gate.evaluate("settings kholo", ShortArray(16000))
        assertEquals(VoiceGateOutcome.BLOCKED_REPLAY, decision.outcome)
    }

    @Test
    fun `unknown intent is blocked for low confidence`() = runBlocking {
        val gate = VoiceGate(verifier = OwnerVerifier())
        val decision = gate.evaluate("aaj mausam kaisa hai", speechLikeAudio())
        assertEquals(VoiceGateOutcome.BLOCKED_LOW_CONFIDENCE, decision.outcome)
    }

    @Test
    fun `prefetchIntent delegates to stage one`() {
        val gate = VoiceGate(verifier = OwnerVerifier())
        assertEquals("scroll", gate.prefetchIntent("neeche").intent)
    }
}
