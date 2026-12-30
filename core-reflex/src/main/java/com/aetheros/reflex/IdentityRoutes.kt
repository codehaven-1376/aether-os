package com.aetheros.reflex

import com.aetheros.common.Lane
import com.aetheros.common.TargetIdentity
import com.aetheros.common.WorkerMesh

/**
 * Zero-coordinate verified acting: route planning.
 *
 * Owner order: "Coordinate majboori mein bhi nahi. Is par trust
 * nahi. We are creating verified trusted app that don't go wrong or
 * speed slow then humans instead fastest ever."
 *
 * So acting is identity routes only, fastest first, each verified
 * by identity match score before it may run and by postcondition
 * delta after. A wrong identity fails the route and the next route
 * is tried; there is no coordinate route to fall back to, ever.
 * Fingerprint/template locate (core-vision-qc) is for SEEING and
 * verifying only — it never produces a tap point.
 */

enum class IdentityActionKind { CLICK, LONG_CLICK, SCROLL, SET_TEXT, OPEN, GLOBAL }

/** What the live tree offers for one identified target. */
data class RouteCapabilities(
    val selfSupportsAction: Boolean = false,
    val ancestorSupportsAction: Boolean = false,
    val focusable: Boolean = false,
    val editable: Boolean = false,
    val intentAvailable: Boolean = false,
    val globalAvailable: Boolean = false,
)

object IdentityRoutePlanner {

    /**
     * Ordered routes for [kind] given live [caps]. Empty when the
     * identity itself does not verify ([identityScore] below the
     * matcher threshold) — a wrong identity runs no route at all.
     * [cachedRoute] (the route that verified last time on this
     * screen version) is tried first when still capable: fastest
     * verified route wins, deterministically.
     */
    fun plan(
        kind: IdentityActionKind,
        caps: RouteCapabilities,
        identityScore: Float,
        cachedRoute: ActRoute? = null,
    ): List<ActRoute> {
        if (kind != IdentityActionKind.GLOBAL &&
            kind != IdentityActionKind.OPEN &&
            identityScore < NodeIdentityMatcher.MIN_MATCH_SCORE
        ) {
            return emptyList()
        }
        val routes = mutableListOf<ActRoute>()
        when (kind) {
            IdentityActionKind.CLICK, IdentityActionKind.LONG_CLICK -> {
                if (caps.selfSupportsAction) routes += ActRoute.NODE_ACTION
                if (caps.ancestorSupportsAction) {
                    routes += ActRoute.ANCESTOR_ACTION
                }
                if (caps.focusable) {
                    routes += ActRoute.FOCUS_CLICK
                    routes += ActRoute.FOCUS_NAV
                }
                if (caps.intentAvailable) routes += ActRoute.INTENT
            }
            IdentityActionKind.SCROLL -> {
                if (caps.selfSupportsAction) routes += ActRoute.NODE_ACTION
                if (caps.ancestorSupportsAction) {
                    routes += ActRoute.ANCESTOR_ACTION
                }
                if (caps.focusable) routes += ActRoute.FOCUS_NAV
            }
            IdentityActionKind.SET_TEXT -> {
                if (caps.editable) routes += ActRoute.SET_TEXT
                if (caps.focusable) routes += ActRoute.FOCUS_CLICK
            }
            IdentityActionKind.OPEN -> {
                if (caps.intentAvailable) routes += ActRoute.INTENT
                if (caps.selfSupportsAction) routes += ActRoute.NODE_ACTION
                if (caps.ancestorSupportsAction) {
                    routes += ActRoute.ANCESTOR_ACTION
                }
            }
            IdentityActionKind.GLOBAL -> {
                if (caps.globalAvailable) routes += ActRoute.GLOBAL
            }
        }
        if (cachedRoute != null && cachedRoute in routes) {
            routes.remove(cachedRoute)
            routes.add(0, cachedRoute)
        }
        return routes
    }

    /**
     * Nearest identity route to offer honestly when no route can act
     * (canvas/game with no node): focus navigation if anything is
     * focusable, else intent opening, else global exit. Never a
     * coordinate.
     */
    fun nearestOffer(caps: RouteCapabilities): ActRoute? = when {
        caps.focusable -> ActRoute.FOCUS_NAV
        caps.intentAvailable -> ActRoute.INTENT
        caps.globalAvailable -> ActRoute.GLOBAL
        else -> null
    }
}

/**
 * Cached winning route per screen version + identity signature.
 * The graph learning layer owns version trust: callers pass the
 * current versionCode and a trust flag; untrusted/stale-version
 * entries are never returned, so a changed app relearns its routes.
 */
class IdentityRouteCache(private val maxEntries: Int = 512) {

    private data class Entry(
        val route: ActRoute,
        val latencyMs: Long,
        val lastUsedMs: Long,
    )

    private val entries = LinkedHashMap<String, Entry>()

    private fun key(
        packageName: String,
        versionCode: Long,
        identity: TargetIdentity,
    ): String = "$packageName@$versionCode|${identity.signature()}"

    @Synchronized
    fun lookup(
        packageName: String,
        versionCode: Long,
        identity: TargetIdentity,
        screenTrusted: Boolean,
    ): ActRoute? {
        if (!screenTrusted) return null
        return entries[key(packageName, versionCode, identity)]?.route
    }

    @Synchronized
    fun record(
        packageName: String,
        versionCode: Long,
        identity: TargetIdentity,
        route: ActRoute,
        latencyMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val k = key(packageName, versionCode, identity)
        entries.remove(k)
        entries[k] = Entry(route, latencyMs, nowMs)
        while (entries.size > maxEntries) {
            val eldest = entries.keys.firstOrNull() ?: break
            entries.remove(eldest)
        }
    }

    /** Drop every cached route for [packageName] (version changed). */
    @Synchronized
    fun invalidatePackage(packageName: String) {
        val prefix = "$packageName@"
        entries.keys.removeAll { it.startsWith(prefix) }
    }

    @Synchronized
    fun size(): Int = entries.size
}

/**
 * Parallel identity verification: score every candidate on the
 * WorkerMesh CRITICAL lane (judge/action never queue behind
 * perception), deterministic best-match merge identical to the
 * sequential matcher. Speed comes from pre-resolution + parallelism,
 * never from trusting a position.
 */
object IdentityVerifier {

    suspend fun bestMatchParallel(
        identity: NodeIdentity,
        candidates: List<UiNodeSnapshot>,
        mesh: WorkerMesh,
    ): Pair<UiNodeSnapshot, Float>? {
        if (candidates.isEmpty()) return null
        val scores = mesh.mapParallel(
            candidates, Lane.CRITICAL,
        ) { candidate -> NodeIdentityMatcher.score(identity, candidate) }
        var best: UiNodeSnapshot? = null
        var bestScore = 0f
        for ((index, candidate) in candidates.withIndex()) {
            val s = scores[index]
            if (s < NodeIdentityMatcher.MIN_MATCH_SCORE) continue
            val current = best
            val better = when {
                current == null -> true
                s > bestScore + 0.01f -> true
                s < bestScore - 0.01f -> false
                else -> area(candidate) < area(current)
            }
            if (better) {
                best = candidate
                bestScore = s
            }
        }
        return best?.let { it to bestScore }
    }

    private fun area(node: UiNodeSnapshot): Long =
        node.bounds.width.toLong() * node.bounds.height.toLong()
}
