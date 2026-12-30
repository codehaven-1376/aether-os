package com.aetheros.graph

import android.content.Context
import com.aetheros.common.AetherWorkers
import com.aetheros.common.Lane
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Persistent UI navigation graph + Screen Learning layer.
 *
 * Owner rule: graph memory is a learning layer, never a trusted
 * archive. Memory is keyed by package + versionCode; a version
 * mismatch purges the package's screens and edges before any use
 * ([ScreenLearningEngine.ensureVersion]), revisits reconcile
 * add/remove/update in place, and Tier-0 known-screen use requires
 * version match + trust. Mistake memory is unchanged: failures raise
 * edge weight, [BLOCK_FAILURE_THRESHOLD] failures with no success
 * block the edge at [BLOCKED_WEIGHT]; weights survive reconciliation
 * only on edges that still exist.
 */
class UiGraphRepository(context: Context) : GraphStore {

    private val dao: GraphDao =
        AetherDatabase.get(context.applicationContext).graphDao()

    val learning: ScreenLearningEngine = ScreenLearningEngine(this)

    // -- GraphStore (Room adapter) ---------------------------------------

    override suspend fun packageVersion(packageName: String) =
        dao.packageVersion(packageName)

    override suspend fun upsertPackageVersion(version: PackageVersionEntity) =
        dao.upsertPackageVersion(version)

    override suspend fun screensForPackage(packageName: String) =
        dao.screensForPackage(packageName)

    override suspend fun screenByHash(hash: Long) = dao.getScreen(hash)

    override suspend fun screenBySignature(packageName: String, signature: Long) =
        dao.screenBySignature(packageName, signature)

    override suspend fun upsertScreen(screen: ScreenEntity) =
        dao.upsertScreen(screen)

    override suspend fun deleteScreensForPackage(packageName: String) =
        dao.deleteScreensForPackage(packageName)

    override suspend fun deleteScreens(hashes: List<Long>) {
        if (hashes.isNotEmpty()) dao.deleteScreens(hashes)
    }

    override suspend fun edgesForPackage(packageName: String) =
        dao.edgesForPackage(packageName)

    override suspend fun allEdges() = dao.allEdges()

    override suspend fun deleteEdgesForPackage(packageName: String) =
        dao.deleteEdgesForPackage(packageName)

    override suspend fun deleteEdgesTouching(hashes: List<Long>) {
        if (hashes.isNotEmpty()) dao.deleteEdgesTouching(hashes)
    }

    override suspend fun deleteEdges(ids: List<Long>) {
        if (ids.isNotEmpty()) dao.deleteEdges(ids)
    }

    override suspend fun insertEdge(edge: EdgeEntity): Long =
        dao.insertEdge(edge)

    // -- Learning entry points -------------------------------------------

    /** Purge-or-trust gate; call before routing/tapping from memory. */
    suspend fun ensureVersion(
        packageName: String,
        versionCode: Long,
        versionName: String?,
    ): VersionTrust = learning.ensureVersion(
        packageName, versionCode, versionName, System.currentTimeMillis(),
    )

    /** Learn/reconcile one observed screen (version gate included). */
    suspend fun observe(observed: ObservedScreen): ReconcileResult =
        learning.observe(observed)

    /**
     * Fire-and-forget learning on the WorkerMesh NORMAL lane: perception
     * and judging never wait behind memory consolidation.
     */
    fun observeAsync(observed: ObservedScreen) {
        learningScope.launch {
            runCatching {
                AetherWorkers.mesh.submit(Lane.NORMAL) {
                    learning.observe(observed)
                }.await()
            }
        }
    }

    /** Tier-0 gate: version match + trust threshold. */
    suspend fun isTrustedKnownScreen(
        packageName: String,
        versionCode: Long,
        screenHash: Long,
    ): Boolean = learning.isTrustedKnownScreen(packageName, versionCode, screenHash)

    /** Records a visit; version mismatch purges first, never trusts stale. */
    suspend fun recordScreen(
        hash: Long,
        packageName: String,
        versionCode: Long,
        versionName: String? = null,
        elements: List<ObservedElement> = emptyList(),
    ) {
        learning.observe(
            ObservedScreen(
                packageName = packageName,
                versionCode = versionCode,
                versionName = versionName,
                screenHash = hash,
                elements = elements,
                nowMs = System.currentTimeMillis(),
            ),
        )
    }

    /**
     * Records a traversal outcome under the app's current version.
     * Stale-version edges were already purged by [ensureVersion], so a
     * recorded edge always belongs to the trusted version.
     */
    suspend fun recordEdge(
        fromHash: Long,
        toHash: Long,
        action: String,
        packageName: String,
        success: Boolean,
        versionCode: Long = 0L,
    ) {
        val now = System.currentTimeMillis()
        val existing = dao.getEdge(fromHash, toHash, action)
        if (existing == null) {
            val successCount = if (success) 1 else 0
            val failureCount = if (success) 0 else 1
            dao.insertEdge(
                EdgeEntity(
                    fromHash = fromHash,
                    toHash = toHash,
                    action = action,
                    packageName = packageName,
                    versionCode = versionCode,
                    successCount = successCount,
                    failureCount = failureCount,
                    weight = computeWeight(successCount, failureCount),
                    lastUsedMs = now,
                ),
            )
        } else {
            val successCount = existing.successCount + if (success) 1 else 0
            val failureCount = existing.failureCount + if (success) 0 else 1
            dao.updateEdge(
                existing.copy(
                    packageName = packageName,
                    versionCode = versionCode,
                    successCount = successCount,
                    failureCount = failureCount,
                    weight = computeWeight(successCount, failureCount),
                    lastUsedMs = now,
                ),
            )
        }
    }

    /** Penalises an edge after a mistake; counts as a failure. */
    suspend fun penalizeEdge(fromHash: Long, toHash: Long, action: String) {
        val now = System.currentTimeMillis()
        val existing = dao.getEdge(fromHash, toHash, action)
        if (existing == null) {
            dao.insertEdge(
                EdgeEntity(
                    fromHash = fromHash,
                    toHash = toHash,
                    action = action,
                    packageName = "",
                    versionCode = 0L,
                    successCount = 0,
                    failureCount = 1,
                    weight = computeWeight(successCount = 0, failureCount = 1),
                    lastUsedMs = now,
                ),
            )
        } else {
            val failureCount = existing.failureCount + 1
            dao.updateEdge(
                existing.copy(
                    failureCount = failureCount,
                    weight = computeWeight(existing.successCount, failureCount),
                    lastUsedMs = now,
                ),
            )
        }
    }

    /**
     * Lowest-cost known route, restricted to edges learned under
     * [versionCode] for [packageName] when given: stale-version memory
     * is never routed, even if a purge has not run yet.
     */
    suspend fun findPath(
        fromHash: Long,
        toHash: Long,
        packageName: String? = null,
        versionCode: Long? = null,
    ): List<GraphEdge> {
        val edges = dao.allEdges()
            .filter { edge ->
                packageName == null || edge.packageName != packageName ||
                    versionCode == null || edge.versionCode == versionCode
            }
            .map { entity ->
                GraphEdge(
                    from = entity.fromHash,
                    to = entity.toHash,
                    action = entity.action,
                    weight = entity.weight,
                    successCount = entity.successCount,
                    failureCount = entity.failureCount,
                )
            }
        return Dijkstra.shortestPath(edges, fromHash, toHash)
    }

    suspend fun screenCount(): Int = dao.screenCount()

    suspend fun edgeCount(): Int = dao.edgeCount()

    suspend fun recentScreens(limit: Int = 20): List<ScreenEntity> =
        dao.recentScreens(limit)

    companion object {
        /** Failures (with zero successes) at which an edge gets blocked. */
        const val BLOCK_FAILURE_THRESHOLD: Int = 3

        private const val BASE_WEIGHT: Double = 1.0
        private const val SUCCESS_DISCOUNT: Double = 0.1
        private const val FAILURE_COST: Double = 0.5
        private const val MIN_WEIGHT: Double = 0.1

        private val learningScope =
            CoroutineScope(SupervisorJob() + Dispatchers.Default)

        fun computeWeight(successCount: Int, failureCount: Int): Double {
            if (successCount == 0 && failureCount >= BLOCK_FAILURE_THRESHOLD) {
                return BLOCKED_WEIGHT
            }
            val weight = BASE_WEIGHT +
                failureCount * FAILURE_COST -
                successCount * SUCCESS_DISCOUNT
            return weight.coerceAtLeast(MIN_WEIGHT)
        }
    }
}
