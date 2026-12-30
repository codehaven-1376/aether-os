package com.aetheros.reflex

import com.aetheros.common.Bounds

/**
 * Turns a raw node tree into its stable, hashable form.
 *
 * Volatile content — clocks, dates, percentages, counters, relative timestamps and
 * ad/sponsored labels — is masked to a fixed marker so that a screen whose only
 * change is the clock ticking hashes identically before and after. Invisible and
 * empty-bounds nodes are dropped, but their (visible) children are promoted in their
 * place so a zero-size container never swallows a whole subtree. Structure, class
 * names, view ids, clickability and bounds are otherwise preserved.
 */
object Canonicalizer {

    // 12:45, 12:45:30, 9:05 PM
    private val TIME_REGEX = Regex("""\b\d{1,2}:\d{2}(?::\d{2})?\s*(?:[AaPp][Mm])?\b""")

    // 30/12/2026, 12-30-26, 2026-12-30
    private val DATE_REGEX = Regex(
        """\b(?:\d{4}[-/]\d{1,2}[-/]\d{1,2}|\d{1,2}[-/]\d{1,2}(?:[-/]\d{2,4})?)\b"""
    )

    // 30 Dec 2026, Dec 30, Wednesday, 30 December
    private val MONTH_DATE_REGEX = Regex(
        """(?i)\b(?:\d{1,2}\s+)?(?:jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?|sep(?:t|tember)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)(?:\s+\d{1,2})?(?:,?\s+\d{4})?\b"""
    )
    private val WEEKDAY_REGEX = Regex(
        """(?i)\b(?:monday|tuesday|wednesday|thursday|friday|saturday|sunday)\b"""
    )

    // 85%, 3.5 %
    private val PERCENT_REGEX = Regex("""\b\d+(?:\.\d+)?\s*%""")

    // 5 min ago, 2 hours ago, 30s ago
    private val RELATIVE_TIME_REGEX = Regex(
        """(?i)\b\d+\s*(?:s|sec|secs|second|seconds|min|mins|minute|minutes|h|hr|hrs|hour|hours|d|day|days|w|week|weeks)\s+ago\b"""
    )

    // A label that is only a number: counters, badges, battery level, unread counts.
    private val PURE_NUMBER_REGEX = Regex("""^[+-]?[\d,]+(?:\.\d+)?$""")

    // Ad markers, either the whole label or an explicit sponsored/advertisement tag.
    private val AD_LABEL_REGEX = Regex("""(?i)^(?:ad|ads|sponsored|advertisement|promoted)$""")
    private val AD_TAG_REGEX = Regex("""(?i)\b(?:sponsored|advertisement)\b""")

    private val WHITESPACE_REGEX = Regex("""\s+""")

    /**
     * True if [text] contains volatile content (clock, date, percentage, counter,
     * relative timestamp, ad label) that must not influence the screen hash.
     */
    fun isVolatile(text: String?): Boolean {
        val value = text?.trim().orEmpty()
        if (value.isEmpty()) return false
        return TIME_REGEX.containsMatchIn(value) ||
            DATE_REGEX.containsMatchIn(value) ||
            MONTH_DATE_REGEX.containsMatchIn(value) ||
            WEEKDAY_REGEX.containsMatchIn(value) ||
            PERCENT_REGEX.containsMatchIn(value) ||
            RELATIVE_TIME_REGEX.containsMatchIn(value) ||
            PURE_NUMBER_REGEX.matches(value) ||
            AD_LABEL_REGEX.matches(value) ||
            AD_TAG_REGEX.containsMatchIn(value)
    }

    /** True if [text] is an ad/sponsored label whose whole subtree is creative content. */
    internal fun isAdLabel(text: String?): Boolean {
        val value = text?.trim().orEmpty()
        if (value.isEmpty()) return false
        return AD_LABEL_REGEX.matches(value) || AD_TAG_REGEX.containsMatchIn(value)
    }

    /**
     * Masks the volatile parts of [text] with fixed markers and normalizes
     * whitespace. Returns null for null/blank input.
     */
    fun maskVolatile(text: String?): String? {
        val value = text?.trim().orEmpty()
        if (value.isEmpty()) return null
        if (AD_LABEL_REGEX.matches(value)) return "<ad>"
        if (PURE_NUMBER_REGEX.matches(value)) return "<num>"
        var masked = value
        masked = RELATIVE_TIME_REGEX.replace(masked, "<ago>")
        masked = TIME_REGEX.replace(masked, "<time>")
        masked = DATE_REGEX.replace(masked, "<date>")
        masked = MONTH_DATE_REGEX.replace(masked, "<date>")
        masked = WEEKDAY_REGEX.replace(masked, "<weekday>")
        masked = PERCENT_REGEX.replace(masked, "<pct>")
        masked = AD_TAG_REGEX.replace(masked, "<ad>")
        return WHITESPACE_REGEX.replace(masked, " ").trim()
    }

    /**
     * Canonical form of [node], or null if the node and all its descendants are
     * invisible / empty-bounds. If the node itself is dropped but several children
     * survive, they are wrapped in a synthetic container spanning their union bounds
     * so no surviving content is lost.
     */
    fun canonicalize(node: UiNodeSnapshot): UiNodeSnapshot? {
        val surviving = canonicalizeAll(node)
        return when (surviving.size) {
            0 -> null
            1 -> surviving[0]
            else -> UiNodeSnapshot(
                text = null,
                contentDescription = null,
                className = "aether.synthetic",
                viewId = null,
                bounds = unionBounds(surviving.map { it.bounds }),
                clickable = false,
                visible = true,
                enabled = true,
                children = surviving,
            )
        }
    }

    private fun canonicalizeAll(node: UiNodeSnapshot): List<UiNodeSnapshot> {
        if (!node.visible || !node.bounds.isValid || node.bounds.width <= 0 || node.bounds.height <= 0) {
            // Drop this node, promote any surviving descendants.
            return node.children.flatMap { canonicalizeAll(it) }
        }
        val adNode = isAdLabel(node.text) || isAdLabel(node.contentDescription)
        val canonicalChildren = if (adNode) {
            // Ad creative below a sponsored label changes constantly; keep the
            // masked label node itself, drop the creative subtree.
            emptyList()
        } else {
            node.children.flatMap { canonicalizeAll(it) }
        }
        return listOf(
            node.copy(
                text = maskVolatile(node.text),
                contentDescription = maskVolatile(node.contentDescription),
                children = canonicalChildren,
            )
        )
    }

    private fun unionBounds(bounds: List<Bounds>): Bounds {
        var left = Int.MAX_VALUE
        var top = Int.MAX_VALUE
        var right = Int.MIN_VALUE
        var bottom = Int.MIN_VALUE
        for (b in bounds) {
            if (b.left < left) left = b.left
            if (b.top < top) top = b.top
            if (b.right > right) right = b.right
            if (b.bottom > bottom) bottom = b.bottom
        }
        return Bounds(left, top, right, bottom)
    }
}
