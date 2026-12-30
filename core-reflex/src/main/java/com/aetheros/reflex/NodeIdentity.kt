package com.aetheros.reflex

import com.aetheros.common.Bounds
import com.aetheros.common.TargetIdentity
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Human-eye identity acting: act on WHO the element is, not on where
 * coordinates claim it is.
 *
 * Owner order: "rokna ni ha, fix krna ha — we can't trust on
 * coordinates." A coordinate tap is a guess about a moving screen:
 * layout shifts, scroll settles late, a dialog slides in, and the tap
 * lands on whatever now sits at those pixels. A human does not tap
 * coordinates; a human recognises the element and touches THAT. So:
 *
 *  1. Tree targets act by identity — the live node is re-resolved
 *     fresh at act time (never a stale snapshot node), matched by
 *     stable identity (viewId / text / contentDescription / class,
 *     bounds only as a weak tie-breaker), and the node's own
 *     ACTION_CLICK / ACTION_SCROLL_* runs. No coordinates involved.
 *  2. There is no coordinate fallback. Owner order: "Coordinate
 *     majboori mein bhi nahi, is par trust nahi." Fingerprint/OCR
 *     seeing verifies WHO a thing is; acting is identity routes
 *     only (see IdentityRoutes). No route = honest reply, never a
 *     coordinate tap.
 *
 * This file is the pure matching core (unit-tested); the live-node
 * walk + performAction lives in [AetherAccessibilityService].
 */

/**
 * Identity-only action routes, fastest first. There is deliberately
 * no coordinate route in this enum and no dispatchGesture anywhere
 * in the action path.
 */
enum class ActRoute {
    /** The node's own ACTION_CLICK / LONG_CLICK / SCROLL_*. */
    NODE_ACTION,

    /** Nearest clickable/scrollable ancestor's own action. */
    ANCESTOR_ACTION,

    /** Focus the identified node, then its own click. */
    FOCUS_CLICK,

    /** Accessibility-focus navigation to the identified node + click. */
    FOCUS_NAV,

    /** ACTION_SET_TEXT on the identified editable node. */
    SET_TEXT,

    /** Intent / deep-link / app-shortcut opening. */
    INTENT,

    /** Global back / home / recents. */
    GLOBAL,
}

/** Outcome of an identity action: route that verified + latency. */
data class RouteOutcome(
    val route: ActRoute,
    val identityScore: Float,
    val latencyMs: Long,
)

/** Stable identity of a tree element, captured at decision time. */
data class NodeIdentity(
    val viewId: String?,
    val text: String?,
    val contentDescription: String?,
    val className: String?,
    /** Bounds at capture time: weak evidence only, never trusted alone. */
    val bounds: Bounds,
    val clickable: Boolean,
) {
    /** Best human label, if any. */
    val label: String?
        get() = text?.trim()?.takeIf { it.isNotEmpty() }
            ?: contentDescription?.trim()?.takeIf { it.isNotEmpty() }

    /** Coordinate-free plan identity (bounds dropped on purpose). */
    fun toTargetIdentity(): TargetIdentity = TargetIdentity(
        viewId = viewId,
        text = text,
        contentDescription = contentDescription,
        className = className,
    )

    companion object {
        /** From a plan identity; bounds unknown = identity-only match. */
        fun fromTargetIdentity(identity: TargetIdentity): NodeIdentity =
            NodeIdentity(
                viewId = identity.viewId,
                text = identity.text,
                contentDescription = identity.contentDescription,
                className = identity.className,
                bounds = Bounds(0, 0, 0, 0),
                clickable = true,
            )

        fun fromSnapshot(node: UiNodeSnapshot): NodeIdentity = NodeIdentity(
            viewId = node.viewId,
            text = node.text,
            contentDescription = node.contentDescription,
            className = node.className,
            bounds = node.bounds,
            clickable = node.clickable,
        )

        /** Identity from a fused eye element (text + bounds only). */
        fun fromLabel(label: String, bounds: Bounds, clickable: Boolean) =
            NodeIdentity(null, label, null, null, bounds, clickable)
    }
}

object NodeIdentityMatcher {

    /** Minimum score to act on a re-resolved node. */
    const val MIN_MATCH_SCORE = 0.55f

    /**
     * Identity score 0..1 between the captured [identity] and a fresh
     * candidate node. Identity fields dominate; bounds contribute at
     * most [BOUNDS_WEIGHT] so a moved element still matches itself and
     * a different element sitting at the old coordinates does not.
     */
    fun score(identity: NodeIdentity, candidate: UiNodeSnapshot): Float {
        if (!candidate.visible) return 0f
        var earned = 0f
        var possible = 0f

        // viewId is the strongest stable identity when present.
        if (!identity.viewId.isNullOrBlank()) {
            possible += VIEW_ID_WEIGHT
            if (identity.viewId == candidate.viewId) earned += VIEW_ID_WEIGHT
        }
        val idLabel = identity.label
        if (!idLabel.isNullOrBlank()) {
            possible += LABEL_WEIGHT
            val candLabel = candidate.text?.trim()?.takeIf { it.isNotEmpty() }
                ?: candidate.contentDescription?.trim()
                    ?.takeIf { it.isNotEmpty() }
            earned += LABEL_WEIGHT * labelSimilarity(idLabel, candLabel)
        }
        if (!identity.className.isNullOrBlank()) {
            possible += CLASS_WEIGHT
            if (identity.className == candidate.className) {
                earned += CLASS_WEIGHT
            }
        }
        if (possible == 0f) {
            // No identity fields at all (bare icon, no id/label/class):
            // bounds are all we have, and they are not trusted — cap
            // below the act threshold so the eye must verify instead.
            return BOUNDS_WEIGHT * boundsSimilarity(
                identity.bounds, candidate.bounds,
            )
        }
        val identityScore = earned / possible
        if (!identity.bounds.isValid) return identityScore
        val boundsScore = boundsSimilarity(identity.bounds, candidate.bounds)
        return (1f - BOUNDS_WEIGHT) * identityScore +
            BOUNDS_WEIGHT * boundsScore
    }

    /**
     * Best fresh match for [identity] among [candidates], or null when
     * nothing reaches [MIN_MATCH_SCORE]. Ties break toward the smaller
     * element (the label, not its container) then document order.
     */
    fun bestMatch(
        identity: NodeIdentity,
        candidates: List<UiNodeSnapshot>,
    ): Pair<UiNodeSnapshot, Float>? {
        var best: UiNodeSnapshot? = null
        var bestScore = 0f
        for (candidate in candidates) {
            val s = score(identity, candidate)
            if (s < MIN_MATCH_SCORE) continue
            val current = best
            val better = when {
                current == null -> true
                s > bestScore + TIE_EPSILON -> true
                s < bestScore - TIE_EPSILON -> false
                else -> area(candidate.bounds) < area(current.bounds)
            }
            if (better) {
                best = candidate
                bestScore = s
            }
        }
        return best?.let { it to bestScore }
    }

    /** 1 = same label, partial for containment, 0 = unrelated/absent. */
    fun labelSimilarity(a: String, b: String?): Float {
        if (b.isNullOrBlank()) return 0f
        val x = a.trim().lowercase()
        val y = b.trim().lowercase()
        if (x == y) return 1f
        if (x.isEmpty() || y.isEmpty()) return 0f
        if (y.contains(x) || x.contains(y)) {
            return 0.75f + 0.25f * min(x.length, y.length) /
                max(x.length, y.length)
        }
        // Token overlap (word order / extra words differ).
        val xTokens = x.split(Regex("\\s+")).toSet()
        val yTokens = y.split(Regex("\\s+")).toSet()
        val shared = xTokens.intersect(yTokens).size
        if (shared == 0) return 0f
        return shared.toFloat() / max(xTokens.size, yTokens.size)
    }

    /**
     * Bounds similarity 0..1: IoU blended with centre distance, so a
     * small shift still scores high but a far-away element scores ~0.
     */
    fun boundsSimilarity(a: Bounds, b: Bounds): Float {
        if (!a.isValid || !b.isValid) return 0f
        val left = max(a.left, b.left)
        val top = max(a.top, b.top)
        val right = min(a.right, b.right)
        val bottom = min(a.bottom, b.bottom)
        val inter = if (right > left && bottom > top) {
            (right - left).toFloat() * (bottom - top)
        } else {
            0f
        }
        val union = area(a).toFloat() + area(b) - inter
        val iou = if (union > 0f) inter / union else 0f
        val dx = abs(a.centerX - b.centerX).toFloat()
        val dy = abs(a.centerY - b.centerY).toFloat()
        val scale = max(max(a.width, a.height), max(b.width, b.height))
            .coerceAtLeast(1).toFloat()
        val centre = (1f - (dx + dy) / (2f * scale)).coerceIn(0f, 1f)
        return 0.6f * iou + 0.4f * centre
    }

    private fun area(bounds: Bounds): Long =
        bounds.width.toLong() * bounds.height.toLong()

    private const val VIEW_ID_WEIGHT = 3f
    private const val LABEL_WEIGHT = 3f
    private const val CLASS_WEIGHT = 1f

    /** Bounds may tip a tie; they may never carry a match alone. */
    private const val BOUNDS_WEIGHT = 0.15f
    private const val TIE_EPSILON = 0.01f
}
