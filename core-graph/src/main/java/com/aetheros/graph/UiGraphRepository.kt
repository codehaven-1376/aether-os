package com.aetheros.graph

import android.content.Context

/**
 * Persistent UI navigation graph: screens the agent has seen and the
 * action edges that move between them.
 *
 * Mistake memory: every edge tracks success/failure counts and a traversal
 * weight. A success lowers the weight (proven route, preferred by
 * [Dijkstra]); a failure raises it. An edge that has failed
 * [BLOCK_FAILURE_THRESHOLD] or more times without ever succeeding is
 * blocked — its weight is set to [BLOCKED_WEIGHT] (-100) and [Dijkstra]
 * will never route through it again. If such an edge is ever executed
 * manually and succeeds, the success count unblocks it and the weight is
 * recomputed normally.
 */
class UiGraphRepository(context: Context) {

    private val dao: GraphDao = AetherDatabase.get(context.applicationContext).graphDao()

    /** Records a visit to a screen, creating it on first sight. */
    suspend fun recordScreen(hash: Long, packageName: String, versionCode: Long) {
        val now = System.currentTimeMillis()
        val existing = dao.getScreen(hash)
        if (existing == null) {
            dao.upsertScreen(
                ScreenEntity(
                    screenHash = hash,
                    packageName = packageName,
                    versionCode = versionCode,
                    firstSeenMs = now,
                    lastSeenMs = now,
                    visitCount = 1,
                )
            )
        } else {
            dao.upsertScreen(
                existing.copy(
                    packageName = packageName,
                    versionCode = versionCode,
                    lastSeenMs = now,
                    visitCount = existing.visitCount + 1,
                )
            )
        }
    }

    /**
     * Records the outcome of taking [action] from [fromHash] to [toHash],
     * updating counts and recomputing the weight (see class docs for the
     * mistake-memory blocking rule).
     */
    suspend fun recordEdge(
        fromHash: Long,
        toHash: Long,
        action: String,
        packageName: String,
        success: Boolean,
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
                    successCount = successCount,
                    failureCount = failureCount,
                    weight = computeWeight(successCount, failureCount),
                    lastUsedMs = now,
                )
            )
        } else {
            val successCount = existing.successCount + if (success) 1 else 0
            val failureCount = existing.failureCount + if (success) 0 else 1
            dao.updateEdge(
                existing.copy(
                    packageName = packageName,
                    successCount = successCount,
                    failureCount = failureCount,
                    weight = computeWeight(successCount, failureCount),
                    lastUsedMs = now,
                )
            )
        }
    }

    /**
     * Penalises an edge after a mistake (wrong screen reached, action had
     * no effect, verification failed). Counts as a failure; repeated
     * penalties with no success block the edge via mistake memory. An
     * unknown edge is created as a failure record so the mistake is still
     * remembered.
     */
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
                    successCount = 0,
                    failureCount = 1,
                    weight = computeWeight(successCount = 0, failureCount = 1),
                    lastUsedMs = now,
                )
            )
        } else {
            val failureCount = existing.failureCount + 1
            dao.updateEdge(
                existing.copy(
                    failureCount = failureCount,
                    weight = computeWeight(existing.successCount, failureCount),
                    lastUsedMs = now,
                )
            )
        }
    }

    /**
     * Lowest-cost known route from [fromHash] to [toHash] as an ordered
     * list of edges, or an empty list when no route is known (or the two
     * hashes are the same screen).
     */
    suspend fun findPath(fromHash: Long, toHash: Long): List<GraphEdge> {
        val edges = dao.allEdges().map { entity ->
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

        /**
         * Traversal cost for an edge with the given history: base cost,
         * discounted per success, raised per failure, floored at
         * [MIN_WEIGHT] — or [BLOCKED_WEIGHT] once mistake memory blocks it.
         */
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
