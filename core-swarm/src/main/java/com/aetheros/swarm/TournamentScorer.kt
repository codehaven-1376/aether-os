package com.aetheros.swarm

/**
 * Ranks provider answers to the same prompt ("tournament" style).
 *
 * Current scoring is a documented HEURISTIC, not a quality judgement:
 *  - error or blank text scores exactly 0;
 *  - length/completeness earns up to 80 points (longer, structured,
 *    properly terminated answers score higher);
 *  - latency subtracts 1 point per second, capped at 20 points.
 *
 * A model-based judge (e.g. asking Gemini to grade the answers) is planned
 * to replace/augment this heuristic later; until then treat the ranking as
 * "most complete-looking answer, fast", not "most correct answer".
 */
object TournamentScorer {

    /** Returns each response paired with its score, sorted best first. */
    fun score(responses: List<SwarmResponse>): List<Pair<SwarmResponse, Double>> =
        responses
            .map { response -> response to scoreOne(response) }
            .sortedByDescending { it.second }

    private fun scoreOne(response: SwarmResponse): Double {
        if (response.error != null || response.text.isBlank()) return 0.0
        val text = response.text.trim()

        // Length: up to 60 points, saturating at 1000 characters.
        val lengthScore = minOf(text.length / 1000.0, 1.0) * 60.0

        // Structure: up to 10 points for paragraphs / list-like lines.
        val structuredLines = text.lines().count { line ->
            val trimmed = line.trim()
            trimmed.startsWith("- ") ||
                trimmed.startsWith("* ") ||
                trimmed.startsWith("#") ||
                (trimmed.length > 2 && trimmed[0].isDigit() && trimmed[1] == '.')
        }
        val blankLines = text.lines().count { it.isBlank() }
        val structureScore = minOf((structuredLines + blankLines) * 2.0, 10.0)

        // Completeness: 10 points for ending like a finished answer.
        val completenessScore = if (text.last() in ".!?`\"')") 10.0 else 0.0

        // Latency penalty: 1 point per second, capped at 20.
        val latencyPenalty = minOf(response.latencyMs / 1000.0, 20.0)

        return (lengthScore + structureScore + completenessScore - latencyPenalty)
            .coerceIn(0.1, 80.0)
    }
}
