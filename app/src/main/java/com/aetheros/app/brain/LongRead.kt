package com.aetheros.app.brain

/**
 * Long-read engine (beat-Skydive limitation #6): scroll-reading a
 * long page/chat/article by identity scroll, collecting tree/OCR
 * text per screen, deduplicating the overlap every scroll repeats,
 * and detecting the end honestly. Answers come only from collected
 * text — never from a model guessing what the page probably said.
 *
 * Pure collector; the router drives scroll + snapshot and feeds
 * screens in. Caps keep crore-byte pages streaming through bounded
 * memory: collection stops at [MAX_CHARS] / [MAX_SCREENS].
 */
class LongReadCollector(
    private val maxScreens: Int = MAX_SCREENS,
    private val maxChars: Int = MAX_CHARS,
) {
    private val lines = ArrayList<String>()
    private val seenLineKeys = HashSet<String>()
    private var lastScreenKey: String? = null
    private var unchangedScreens = 0

    var screensRead: Int = 0
        private set
    var reachedEnd: Boolean = false
        private set
    var hitCap: Boolean = false
        private set

    val collectedChars: Int get() = lines.sumOf { it.length + 1 }
    val lineCount: Int get() = lines.size

    /**
     * Feed one screen's visible lines. Returns how many NEW lines
     * were added. A screen identical to the previous one (scroll did
     * not move) counts toward end detection: two in a row = end.
     */
    fun addScreen(screenLines: List<String>): Int {
        if (reachedEnd || hitCap) return 0
        screensRead++
        val cleaned = screenLines
            .map { it.replace(Regex("\\s+"), " ").trim() }
            .filter { it.isNotEmpty() }
        val screenKey = cleaned.joinToString("\n").hashCode().toString() +
            ":" + cleaned.size
        if (screenKey == lastScreenKey) {
            unchangedScreens++
            if (unchangedScreens >= 2) reachedEnd = true
            return 0
        }
        unchangedScreens = 0
        lastScreenKey = screenKey

        var added = 0
        for (line in cleaned) {
            val key = line.lowercase()
            if (key in seenLineKeys) continue
            if (collectedChars + line.length > maxChars) {
                hitCap = true
                break
            }
            seenLineKeys += key
            lines += line
            added++
        }
        if (screensRead >= maxScreens) hitCap = true
        // A full screen with zero new lines means we are re-reading
        // the same content: treat as end, not infinite scroll.
        if (added == 0 && cleaned.isNotEmpty()) {
            unchangedScreens++
            if (unchangedScreens >= 2) reachedEnd = true
        }
        return added
    }

    fun shouldContinue(): Boolean = !reachedEnd && !hitCap

    fun collectedText(): String = lines.joinToString("\n")

    /**
     * Extractive answer: lines sharing words with the question,
     * best first, from collected text only. Empty when nothing
     * collected matches — the caller says so honestly.
     */
    fun answerFromCollected(question: String, maxLines: Int = 5): List<String> {
        val queryWords = question.lowercase()
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length > 2 }
            .toSet()
        if (queryWords.isEmpty()) return emptyList()
        return lines
            .map { line ->
                val lower = line.lowercase()
                line to queryWords.count { lower.contains(it) }
            }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
            .take(maxLines)
            .map { it.first }
    }

    /** Short extractive summary: first lines + longest informative lines. */
    fun summary(maxLines: Int = 8): List<String> {
        if (lines.size <= maxLines) return lines.toList()
        val head = lines.take(3)
        val rest = lines.drop(3)
            .sortedByDescending { it.length }
            .take(maxLines - head.size)
        return head + rest
    }

    companion object {
        const val MAX_SCREENS = 40
        const val MAX_CHARS = 120_000
    }
}
