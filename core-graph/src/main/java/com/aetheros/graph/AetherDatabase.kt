package com.aetheros.graph

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

/**
 * Graph memory database. Schema v2 adds version trust (package_versions,
 * per-screen signature/elements/trust, per-edge versionCode).
 *
 * Migration policy: destructive fallback is deliberate and safe here —
 * the graph is a relearnable cache of observed screens, never user data.
 * Losing it costs re-observation, never correctness; a hand-written
 * migration would preserve exactly the stale-version memory the owner
 * ordered never to trust.
 */
@Database(
    entities = [ScreenEntity::class, EdgeEntity::class, PackageVersionEntity::class],
    version = 2,
    exportSchema = false,
)
abstract class AetherDatabase : RoomDatabase() {

    abstract fun graphDao(): GraphDao

    companion object {
        @Volatile
        private var instance: AetherDatabase? = null

        fun get(context: Context): AetherDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AetherDatabase::class.java,
                    "aetheros_graph.db",
                )
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { instance = it }
            }
    }
}
