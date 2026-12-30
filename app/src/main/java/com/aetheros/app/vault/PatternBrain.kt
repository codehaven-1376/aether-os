package com.aetheros.app.vault

import com.aetheros.common.PatternAlternative
import com.aetheros.common.ProtectedZones
import com.aetheros.reflex.UiNodeSnapshot

/**
 * Pattern route, invented the identity way (owner order: find a
 * way, invent it). A pattern lock is a sequence of dot IDENTITIES,
 * not a drawn gesture: the vault stores the dot sequence (e.g.
 * 1-2-5-8), the grid dots are detected as accessibility nodes /
 * virtual nodes, each dot is re-resolved live and connected via
 * its own accessibility focus/action. Coordinates are never
 * dispatched — bounds are used only to READ which dot is which
 * (grid ordering), exactly like a human eye reads the grid.
 *
 * Non-negotiable safeguards:
 *  - App-level pattern lock ONLY, inside an app the user opened
 *    with an explicit `vault login` command. Device lock screen
 *    (systemui/keyguard) and protected banking/wallet/settings
 *    packages are refused by construction.
 *  - Pattern entries must be fingerprint-bound: the user gives
 *    their finger ONCE to authorise the vault, then the agent
 *    does the pattern per app so the user is not disturbed.
 *  - One attempt per command, verified by unlock delta. Failure
 *    stops — no retry loop, no lockout risk.
 *  - If the dots expose no identity actions (single custom
 *    canvas view with no nodes), the route honestly fails to the
 *    PIN/password alternative or the user's finger. No
 *    coordinate gesture drawing, no dispatchGesture, ever.
 */

/** One pattern dot as an identity, never as a tap point. */
data class PatternDot(
    /** Grid position 1..9, reading order (1 top-left, 9 bottom-right). */
    val position: Int,
    /** Snapshot node carrying this dot's identity. */
    val node: UiNodeSnapshot,
    /** True when the dot node exposes its own click action. */
    val hasIdentityAction: Boolean,
)

object PatternBrain {

    /** Pattern grids are 3x3 in every app lock we accept. */
    const val GRID_DOTS = 9

    /** Android patterns connect at least 4 dots. */
    const val MIN_DOTS = 4

    /**
     * Parse a user-typed dot sequence: "1-2-5-8", "1258",
     * "1,2,5,8", "1 2 5 8" all mean the same. Valid: 4-9 dots,
     * each 1..9, no dot repeated (Android pattern rule). Null
     * when invalid — caller asks again, nothing is stored.
     */
    fun parseSequence(raw: String): List<Int>? {
        val digits = raw.filter { it.isDigit() }
            .map { it.digitToInt() }
        if (digits.size !in MIN_DOTS..GRID_DOTS) return null
        if (digits.any { it !in 1..GRID_DOTS }) return null
        if (digits.toSet().size != digits.size) return null
        // Reject input that carried other meaningful characters
        // (letters), so a password typed by mistake is not
        // silently turned into a pattern.
        if (raw.any { it.isLetter() }) return null
        return digits
    }

    /** Canonical stored form, e.g. "1-2-5-8". */
    fun formatSequence(sequence: List<Int>): String =
        sequence.joinToString("-")

    /** True for a "use pattern instead" style label. */
    fun isPatternLabel(text: String?): Boolean =
        PatternAlternative.isAlternativeLabel(text)

    /** First pattern-alternative label among visible texts. */
    fun findPatternLabel(texts: List<String>): String? =
        PatternAlternative.findLabel(texts)

    /**
     * Detect a 3x3 dot grid among snapshot nodes. Dots are
     * small, roughly square, visible nodes whose identity hints
     * at a pattern (viewId/text/description containing "pattern"
     * or "dot", or a bare clickable cell in a 3x3 arrangement).
     * Positions come from grid ordering of bounds — reading the
     * grid like an eye, never dispatching to those bounds.
     * Returns exactly 9 dots in position order, or empty when
     * no trustworthy grid is present (canvas single-view locks
     * land here and honestly fail to PIN/finger).
     */
    fun detectDots(nodes: List<UiNodeSnapshot>): List<PatternDot> {
        val hinted = nodes.filter { node ->
            if (!node.visible || node.editable) return@filter false
            val identity = listOfNotNull(
                node.viewId, node.text, node.contentDescription,
            ).joinToString(" ").lowercase()
            (identity.contains("pattern") || identity.contains("dot")) &&
                node.bounds.width > 0 && node.bounds.height > 0
        }
        val cells = when {
            hinted.size == GRID_DOTS -> hinted
            else -> bareGridCells(nodes)
        }
        if (cells.size != GRID_DOTS) return emptyList()
        // Grid ordering: sort into 3 rows by centre-y bands,
        // then left-to-right inside each row.
        val byY = cells.sortedBy { it.bounds.centerY }
        val rows = byY.chunked(3)
        if (rows.any { it.size != 3 }) return emptyList()
        // Rows must be vertically separated and columns aligned,
        // otherwise this is not a 3x3 grid we can trust.
        val rowCentres = rows.map { row ->
            row.map { it.bounds.centerY }.average()
        }
        if (rowCentres.zipWithNext().any { (a, b) -> b - a < 8 }) {
            return emptyList()
        }
        val ordered = rows.flatMap { row ->
            row.sortedBy { it.bounds.centerX }
        }
        // A dot is only actable when its identity distinguishes
        // it from the other eight: live re-resolution must find
        // THIS dot, never a look-alike at another position.
        // Bare identical cells are seen, but never acted on.
        val identityKeys = ordered.map { node ->
            listOfNotNull(
                node.viewId, node.text, node.contentDescription,
            ).joinToString("|").lowercase()
        }
        return ordered.mapIndexed { index, node ->
            val key = identityKeys[index]
            PatternDot(
                position = index + 1,
                node = node,
                hasIdentityAction = node.clickable && node.enabled &&
                    key.isNotBlank() &&
                    identityKeys.count { it == key } == 1,
            )
        }
    }

    /**
     * Bare 3x3 arrangement fallback: exactly 9 visible clickable
     * square-ish cells of similar size with no text, arranged in
     * a grid. Anything ambiguous returns empty — guessing which
     * cells are pattern dots risks a wrong attempt and lockout.
     */
    private fun bareGridCells(
        nodes: List<UiNodeSnapshot>,
    ): List<UiNodeSnapshot> {
        val cells = nodes.filter { node ->
            node.visible && node.clickable && !node.editable &&
                node.text.isNullOrBlank() &&
                node.bounds.width > 0 && node.bounds.height > 0 &&
                node.bounds.width in
                    (node.bounds.height * 2 / 3)..
                    (node.bounds.height * 3 / 2)
        }
        if (cells.size != GRID_DOTS) return emptyList()
        val widths = cells.map { it.bounds.width }
        val spread = (widths.max() - widths.min()).toDouble() /
            widths.average()
        if (spread > 0.35) return emptyList()
        return cells
    }

    /** Map a stored sequence to dot identities, in order. */
    fun mapSequence(
        sequence: List<Int>,
        dots: List<PatternDot>,
    ): List<PatternDot>? {
        if (dots.size != GRID_DOTS) return null
        val byPosition = dots.associateBy { it.position }
        val mapped = sequence.map { byPosition[it] ?: return null }
        // Every dot in the sequence must expose an identity
        // action before we start: a half-entered pattern counts
        // as a wrong attempt in many apps.
        if (mapped.any { !it.hasIdentityAction }) return null
        return mapped
    }

    sealed interface PatternVerdict {
        /** Route may run: one attempt, identity actions only. */
        data object Allowed : PatternVerdict

        /** Refused with an honest reason; fall back, never draw. */
        data class Refused(val reason: String) : PatternVerdict
    }

    /**
     * Decision table for the pattern route. Every guard must
     * hold; the first failure refuses with its reason.
     */
    fun verdict(
        packageName: String,
        entry: VaultEntryMeta?,
        hasStoredPattern: Boolean,
        dots: List<PatternDot>,
        sequence: List<Int>?,
    ): PatternVerdict {
        if (packageName == "com.android.systemui" ||
            packageName.contains("keyguard")
        ) {
            return PatternVerdict.Refused(
                "Ye phone ki lock screen hai, pattern yahan " +
                    "kabhi nahi lagaoon ga.",
            )
        }
        if (ProtectedZones.isProtectedPackage(packageName)) {
            return PatternVerdict.Refused(
                "Ye protected app hai, pattern nahi lagaoon ga.",
            )
        }
        if (entry != null &&
            entry.lockKind != VaultLockKind.APP
        ) {
            return PatternVerdict.Refused(
                "Pattern sirf app lock ke liye hai.",
            )
        }
        if (entry == null || !hasStoredPattern) {
            return PatternVerdict.Refused(
                "Is app ka pattern vault mein nahi hai.",
            )
        }
        if (!entry.biometricBound) {
            return PatternVerdict.Refused(
                "Pattern wali entry fingerprint-bound honi " +
                    "chahiye. 'vault add ${entry.label}' se " +
                    "fingerprint ke sath dobara save karen.",
            )
        }
        val bound = entry.packageName
        if (bound != null && bound != packageName) {
            return PatternVerdict.Refused(
                "Ye vault entry ${entry.label} ke liye hai, " +
                    "is app ke liye nahi.",
            )
        }
        if (sequence == null) {
            return PatternVerdict.Refused(
                "Save kiya pattern parha nahi gaya.",
            )
        }
        if (dots.size != GRID_DOTS) {
            return PatternVerdict.Refused(
                "Pattern ke dots pehchan se nahi mile. " +
                    "PIN/password wala raasta ya ungli lagegi.",
            )
        }
        if (mapSequence(sequence, dots) == null) {
            return PatternVerdict.Refused(
                "Pattern dots par identity action nahi hai. " +
                    "PIN/password wala raasta ya ungli lagegi.",
            )
        }
        return PatternVerdict.Allowed
    }
}
