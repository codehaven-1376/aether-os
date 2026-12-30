package com.aetheros.swarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TournamentScorerTest {

    private fun response(
        provider: SwarmProvider,
        text: String,
        latencyMs: Long,
        error: String? = null,
    ) = SwarmResponse(provider = provider, text = text, latencyMs = latencyMs, error = error)

    @Test
    fun score_ordersBestFirstAndErrorsScoreZero() {
        val longAnswer = "This is a complete answer.\n\n- point one\n- point two\n" +
            "It explains the topic in enough detail to be useful.".repeat(6)
        val responses = listOf(
            response(SwarmProvider.GROQ, "Short.", latencyMs = 500),
            response(SwarmProvider.GEMINI, "", latencyMs = 100, error = "HTTP 429"),
            response(SwarmProvider.OPENROUTER, longAnswer, latencyMs = 800),
        )

        val scored = TournamentScorer.score(responses)

        assertEquals(SwarmProvider.OPENROUTER, scored[0].first.provider)
        assertEquals(SwarmProvider.GROQ, scored[1].first.provider)
        assertEquals(SwarmProvider.GEMINI, scored[2].first.provider)
        assertEquals(0.0, scored[2].second, 0.0)
        assertTrue(scored[0].second > scored[1].second)
        assertTrue(scored[1].second > 0.0)
    }

    @Test
    fun score_blankTextScoresZero() {
        val scored = TournamentScorer.score(
            listOf(response(SwarmProvider.DEEPSEEK, "   ", latencyMs = 10))
        )
        assertEquals(0.0, scored.single().second, 0.0)
    }
}
