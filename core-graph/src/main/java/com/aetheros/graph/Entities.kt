package com.aetheros.graph

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One observed UI screen, identified by its structural [screenHash]
 * (computed by the accessibility layer from the view hierarchy).
 */
@Entity(tableName = "screens")
data class ScreenEntity(
    @PrimaryKey val screenHash: Long,
    val packageName: String,
    val versionCode: Long,
    val firstSeenMs: Long,
    val lastSeenMs: Long,
    val visitCount: Int,
)

/**
 * One directed transition between two screens caused by [action]
 * (a stable action descriptor string, e.g. "click:com.app:id/login").
 *
 * [weight] is the traversal cost used by [Dijkstra]: successes lower it,
 * failures raise it. A weight of [BLOCKED_WEIGHT] (-100.0) marks the edge
 * as blocked by mistake memory — see [UiGraphRepository].
 */
@Entity(
    tableName = "edges",
    indices = [Index(value = ["fromHash", "toHash", "action"], unique = true)],
)
data class EdgeEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val fromHash: Long,
    val toHash: Long,
    val action: String,
    val packageName: String,
    val successCount: Int,
    val failureCount: Int,
    val weight: Double,
    val lastUsedMs: Long,
)

/** Weight value that marks an edge as blocked by mistake memory. */
const val BLOCKED_WEIGHT: Double = -100.0
