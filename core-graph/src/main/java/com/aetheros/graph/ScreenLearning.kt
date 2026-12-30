package com.aetheros.graph

import kotlin.math.max
import kotlin.math.min

/**
 * Screen Learning layer (owner order #1): graph memory is a learning
 * layer, not a trusted archive.
 *
 *  - Version trust: memory is keyed by package + versionCode. The moment
 *    an app's current version differs from the stored one, every screen
 *    and edge learned under the old version is purged before any use —
 *    stale-version memory is never routed or tapped from. The app is
 *    relearned fresh under the new version.
 *  - Change reconciliation: revisiting a known screen diffs learned vs
 *    observed elements — new added, vanished removed, moved/changed
 *    updated in place. Edges to removed screens are deleted; mistake
 *    weights survive only on edges that still exist.
 *  - Trust: each screen carries lastSeen / seenCount / changeCount and
 *    a trust score. Tier-0 known-screen use requires version match AND
 *    trust at/above [TRUST_THRESHOLD]; frequent change decays trust.
 *
 * Pure logic over a [GraphStore] so it is unit-testable without Room.
 */

/** One observed element of a screen, reduced to its learnable identity. */
data class ObservedElement(
    /** Stable key: viewId, else normalised text, else class+coarse cell. */
    val key: String,
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val clickable: Boolean,
)

/** One screen observation fed to the learning layer. */
data class ObservedScreen(
    val packageName: String,
    val versionCode: Long,
    val versionName: String?,
    val screenHash: Long,
    val elements: List<ObservedElement>,
    val nowMs: Long,
)

enum class VersionTrust {
    /** Stored memory matches the running app version. */
    TRUSTED,

    /** No memory existed; this version is now the trusted one. */
    NEW,

    /** Version changed: old memory purged, relearn fresh. */
    PURGED_STALE,
}

data class ReconcileResult(
    val screenHash: Long,
    val added: Int,
    val removed: Int,
    val updated: Int,
    val trustScore: Double,
    val isNewScreen: Boolean,
)

/** Storage the learning engine needs; Room adapter lives in the repository. */
interface GraphStore {
    suspend fun packageVersion(packageName: String): PackageVersionEntity?
    suspend fun upsertPackageVersion(version: PackageVersionEntity)
    suspend fun screensForPackage(packageName: String): List<ScreenEntity>
    suspend fun screenByHash(hash: Long): ScreenEntity?
    suspend fun screenBySignature(packageName: String, signature: Long): ScreenEntity?
    suspend fun upsertScreen(screen: ScreenEntity)
    suspend fun deleteScreensForPackage(packageName: String)
    suspend fun deleteScreens(hashes: List<Long>)
    suspend fun edgesForPackage(packageName: String): List<EdgeEntity>
    suspend fun allEdges(): List<EdgeEntity>
    suspend fun deleteEdgesForPackage(packageName: String)
    suspend fun deleteEdgesTouching(hashes: List<Long>)
    suspend fun deleteEdges(ids: List<Long>)
    suspend fun insertEdge(edge: EdgeEntity): Long
}

/** Element list <-> single digest string stored on the screen row. */
object ElementCodec {
    private const val SEP = "\u001F"
    private const val FIELD = "\u001E"

    fun encode(elements: List<ObservedElement>): String =
        elements.sortedBy { it.key }.joinToString(SEP) { e ->
            listOf(
                e.key, e.text, e.left, e.top, e.right, e.bottom,
                if (e.clickable) 1 else 0,
            ).joinToString(FIELD)
        }

    fun decode(digest: String): List<ObservedElement> {
        if (digest.isEmpty()) return emptyList()
        return digest.split(SEP).mapNotNull { part ->
            val f = part.split(FIELD)
            if (f.size != 7) return@mapNotNull null
            ObservedElement(
                key = f[0], text = f[1],
                left = f[2].toIntOrNull() ?: return@mapNotNull null,
                top = f[3].toIntOrNull() ?: return@mapNotNull null,
                right = f[4].toIntOrNull() ?: return@mapNotNull null,
                bottom = f[5].toIntOrNull() ?: return@mapNotNull null,
                clickable = f[6] == "1",
            )
        }
    }
}

object ScreenIdentity {
    /**
     * Structural signature: FNV-1a over sorted stable element keys.
     * Text/bounds wobble does not change it, so a screen whose content
     * changed slightly reconciles in place; a genuinely different
     * screen (different key set) gets a different signature.
     */
    fun signature(elements: List<ObservedElement>): Long {
        var hash = -3750763034362895579L
        for (key in elements.map { it.key }.sorted()) {
            for (ch in key) {
                hash = hash xor ch.code.toLong()
                hash *= 1099511628211L
            }
            hash = hash xor 0xFFL
            hash *= 1099511628211L
        }
        return hash
    }

    /** Stable key for an element without a viewId. */
    fun fallbackKey(text: String, className: String?, left: Int, top: Int): String {
        val label = text.trim().lowercase()
        return if (label.isNotEmpty()) {
            "text:$label"
        } else {
            // Coarse 120px cell: small layout shifts keep identity.
            "cell:${className ?: "?"}:${left / 120},${top / 120}"
        }
    }
}

object TrustScore {
    /**
     * Trust grows with repeat sightings, decays with frequent change.
     * Fresh screen starts mid; stable revisits approach 1; a screen
     * that changes most visits sinks below the Tier-0 threshold.
     */
    fun compute(seenCount: Int, changeCount: Int): Double {
        if (seenCount <= 0) return 0.0
        val stability = 1.0 - (changeCount.toDouble() / seenCount).coerceIn(0.0, 1.0)
        val familiarity = min(1.0, seenCount / 5.0)
        return (0.35 + 0.65 * stability * familiarity).coerceIn(0.0, 1.0)
    }
}

const val TRUST_THRESHOLD: Double = 0.6

/** History cap: learned screens kept per package (oldest pruned). */
const val MAX_SCREENS_PER_PACKAGE: Int = 500

class ScreenLearningEngine(private val store: GraphStore) {

    /**
     * Gate every use of graph memory through here. On version mismatch
     * the package's screens + edges are purged BEFORE returning, so no
     * caller can route or tap from stale-version memory.
     */
    suspend fun ensureVersion(
        packageName: String,
        versionCode: Long,
        versionName: String?,
        nowMs: Long,
    ): VersionTrust {
        val stored = store.packageVersion(packageName)
        if (stored != null && stored.versionCode == versionCode) {
            return VersionTrust.TRUSTED
        }
        val hadMemory = stored != null ||
            store.screensForPackage(packageName).isNotEmpty()
        if (hadMemory) {
            // Remove previous: nothing learned under another version
            // survives, including edges other packages point here with.
            val staleHashes = store.screensForPackage(packageName)
                .map { it.screenHash }
            store.deleteEdgesForPackage(packageName)
            if (staleHashes.isNotEmpty()) store.deleteEdgesTouching(staleHashes)
            store.deleteScreensForPackage(packageName)
        }
        store.upsertPackageVersion(
            PackageVersionEntity(packageName, versionCode, versionName, nowMs),
        )
        return if (hadMemory) VersionTrust.PURGED_STALE else VersionTrust.NEW
    }

    /**
     * Learn/reconcile one observed screen. Caller must have passed
     * [ensureVersion] for this package+version first (observe does it).
     */
    suspend fun observe(observed: ObservedScreen): ReconcileResult {
        ensureVersion(
            observed.packageName, observed.versionCode,
            observed.versionName, observed.nowMs,
        )
        val signature = ScreenIdentity.signature(observed.elements)
        val existing = store.screenByHash(observed.screenHash)
            ?.takeIf {
                it.packageName == observed.packageName &&
                    it.versionCode == observed.versionCode
            }
            ?: store.screenBySignature(observed.packageName, signature)
                ?.takeIf { it.versionCode == observed.versionCode }

        if (existing == null) {
            val trust = TrustScore.compute(seenCount = 1, changeCount = 0)
            store.upsertScreen(
                ScreenEntity(
                    screenHash = observed.screenHash,
                    packageName = observed.packageName,
                    versionCode = observed.versionCode,
                    versionName = observed.versionName,
                    structuralSignature = signature,
                    elementDigest = ElementCodec.encode(observed.elements),
                    firstSeenMs = observed.nowMs,
                    lastSeenMs = observed.nowMs,
                    visitCount = 1,
                    changeCount = 0,
                    lastChangeMs = observed.nowMs,
                    trustScore = trust,
                ),
            )
            prunePackage(observed.packageName)
            return ReconcileResult(
                observed.screenHash, observed.elements.size, 0, 0, trust, true,
            )
        }

        // Reconcile: add new, remove vanished, update moved/changed.
        val learned = ElementCodec.decode(existing.elementDigest)
            .associateBy { it.key }
        val seen = observed.elements.associateBy { it.key }
        val added = seen.keys - learned.keys
        val removed = learned.keys - seen.keys
        val updated = seen.keys.intersect(learned.keys).count { key ->
            val a = learned.getValue(key)
            val b = seen.getValue(key)
            a.text != b.text || a.left != b.left || a.top != b.top ||
                a.right != b.right || a.bottom != b.bottom ||
                a.clickable != b.clickable
        }
        val changed = added.isNotEmpty() || removed.isNotEmpty() || updated > 0
        val seenCount = existing.visitCount + 1
        val changeCount = existing.changeCount + if (changed) 1 else 0
        val trust = TrustScore.compute(seenCount, changeCount)

        // Same screen, new canonical hash: move the row, keep history,
        // and repoint edges; edges whose target vanished are deleted
        // below via the removed-screen sweep.
        if (existing.screenHash != observed.screenHash) {
            store.deleteScreens(listOf(existing.screenHash))
            repointEdges(existing.screenHash, observed.screenHash)
        }
        store.upsertScreen(
            existing.copy(
                screenHash = observed.screenHash,
                versionCode = observed.versionCode,
                versionName = observed.versionName,
                structuralSignature = signature,
                elementDigest = ElementCodec.encode(observed.elements),
                lastSeenMs = observed.nowMs,
                visitCount = seenCount,
                changeCount = changeCount,
                lastChangeMs = if (changed) observed.nowMs
                else existing.lastChangeMs,
                trustScore = trust,
            ),
        )
        return ReconcileResult(
            observed.screenHash, added.size, removed.size, updated,
            trust, false,
        )
    }

    /**
     * Tier-0 known-screen gate: version must match the trusted version
     * AND the screen's trust must clear [TRUST_THRESHOLD]. Anything else
     * is treated as unknown and goes through the judge.
     */
    suspend fun isTrustedKnownScreen(
        packageName: String,
        versionCode: Long,
        screenHash: Long,
    ): Boolean {
        val stored = store.packageVersion(packageName) ?: return false
        if (stored.versionCode != versionCode) return false
        val screen = store.screenByHash(screenHash) ?: return false
        return screen.packageName == packageName &&
            screen.versionCode == versionCode &&
            screen.trustScore >= TRUST_THRESHOLD
    }

    /** Delete edges pointing at screens that no longer exist. */
    suspend fun sweepStaleEdges(packageName: String): Int {
        val live = store.screensForPackage(packageName)
            .map { it.screenHash }.toSet()
        val stale = store.edgesForPackage(packageName).filter { edge ->
            edge.fromHash !in live || edge.toHash !in live
        }
        if (stale.isNotEmpty()) store.deleteEdges(stale.map { it.id })
        return stale.size
    }

    private suspend fun repointEdges(oldHash: Long, newHash: Long) {
        // Edges keep their mistake weights: the route still exists, only
        // the screen's canonical hash moved with its content.
        val touching = store.allEdges().filter {
            it.fromHash == oldHash || it.toHash == oldHash
        }
        for (edge in touching) {
            store.deleteEdges(listOf(edge.id))
            store.insertEdge(
                edge.copy(
                    id = 0,
                    fromHash = if (edge.fromHash == oldHash) newHash else edge.fromHash,
                    toHash = if (edge.toHash == oldHash) newHash else edge.toHash,
                ),
            )
        }
    }

    private suspend fun prunePackage(packageName: String) {
        val screens = store.screensForPackage(packageName)
        if (screens.size <= MAX_SCREENS_PER_PACKAGE) return
        val excess = screens
            .sortedWith(compareBy({ it.trustScore }, { it.lastSeenMs }))
            .take(screens.size - MAX_SCREENS_PER_PACKAGE)
        val hashes = excess.map { it.screenHash }
        store.deleteEdgesTouching(hashes)
        store.deleteScreens(hashes)
    }
}

/** Diff summary helper (pure, tested): added/removed/updated counts. */
fun reconcileCounts(
    learned: List<ObservedElement>,
    observed: List<ObservedElement>,
): Triple<Int, Int, Int> {
    val a = learned.associateBy { it.key }
    val b = observed.associateBy { it.key }
    val updated = b.keys.intersect(a.keys).count { a[it] != b[it] }
    return Triple(
        max(0, b.size - a.keys.intersect(b.keys).size),
        max(0, a.size - a.keys.intersect(b.keys).size),
        updated,
    )
}
