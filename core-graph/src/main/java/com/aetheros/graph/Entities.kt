package com.aetheros.graph

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One learned UI screen. Identity is [screenHash] (canonical hash) plus
 * [structuralSignature] (stable element-key signature): minor content
 * change reconciles in place under the same signature instead of
 * duplicating the screen forever. Memory is only trusted for the exact
 * [packageName] + [versionCode] it was learned under — see
 * [ScreenLearningEngine.ensureVersion].
 */
@Entity(
    tableName = "screens",
    indices = [
        Index(value = ["packageName", "versionCode"]),
        Index(value = ["packageName", "structuralSignature"]),
    ],
)
data class ScreenEntity(
    @PrimaryKey val screenHash: Long,
    val packageName: String,
    val versionCode: Long,
    val versionName: String?,
    val structuralSignature: Long,
    /** Encoded learned elements (see ElementCodec in ScreenLearning). */
    val elementDigest: String,
    val firstSeenMs: Long,
    val lastSeenMs: Long,
    val visitCount: Int,
    val changeCount: Int,
    val lastChangeMs: Long,
    val trustScore: Double,
)

/**
 * One directed transition between two screens caused by [action].
 * Keyed to the app [versionCode] it was learned under; edges from a
 * stale version are purged with their screens and never routed.
 *
 * [weight] is the traversal cost used by [Dijkstra]. A weight of
 * [BLOCKED_WEIGHT] (-100.0) marks the edge as blocked by mistake memory.
 */
@Entity(
    tableName = "edges",
    indices = [
        Index(value = ["fromHash", "toHash", "action"], unique = true),
        Index(value = ["packageName", "versionCode"]),
    ],
)
data class EdgeEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val fromHash: Long,
    val toHash: Long,
    val action: String,
    val packageName: String,
    val versionCode: Long,
    val successCount: Int,
    val failureCount: Int,
    val weight: Double,
    val lastUsedMs: Long,
)

/** The app version graph memory is currently trusted for, per package. */
@Entity(tableName = "package_versions")
data class PackageVersionEntity(
    @PrimaryKey val packageName: String,
    val versionCode: Long,
    val versionName: String?,
    val updatedMs: Long,
)

/** Weight value that marks an edge as blocked by mistake memory. */
const val BLOCKED_WEIGHT: Double = -100.0
