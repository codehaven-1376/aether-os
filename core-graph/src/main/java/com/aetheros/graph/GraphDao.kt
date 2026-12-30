package com.aetheros.graph

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update

@Dao
interface GraphDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertScreen(screen: ScreenEntity)

    @Query("SELECT * FROM screens WHERE screenHash = :hash")
    suspend fun getScreen(hash: Long): ScreenEntity?

    @Query(
        "SELECT * FROM screens WHERE packageName = :packageName " +
            "AND structuralSignature = :signature LIMIT 1"
    )
    suspend fun screenBySignature(packageName: String, signature: Long): ScreenEntity?

    @Query("SELECT * FROM screens WHERE packageName = :packageName")
    suspend fun screensForPackage(packageName: String): List<ScreenEntity>

    @Query("SELECT * FROM screens ORDER BY lastSeenMs DESC")
    suspend fun allScreens(): List<ScreenEntity>

    @Query("SELECT * FROM screens ORDER BY lastSeenMs DESC LIMIT :limit")
    suspend fun recentScreens(limit: Int): List<ScreenEntity>

    @Query("SELECT COUNT(*) FROM screens")
    suspend fun screenCount(): Int

    @Query("DELETE FROM screens WHERE packageName = :packageName")
    suspend fun deleteScreensForPackage(packageName: String)

    @Query("DELETE FROM screens WHERE screenHash IN (:hashes)")
    suspend fun deleteScreens(hashes: List<Long>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPackageVersion(version: PackageVersionEntity)

    @Query("SELECT * FROM package_versions WHERE packageName = :packageName")
    suspend fun packageVersion(packageName: String): PackageVersionEntity?

    @Query(
        "SELECT * FROM edges WHERE fromHash = :fromHash AND toHash = :toHash " +
            "AND action = :action LIMIT 1"
    )
    suspend fun getEdge(fromHash: Long, toHash: Long, action: String): EdgeEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEdge(edge: EdgeEntity): Long

    @Update
    suspend fun updateEdge(edge: EdgeEntity)

    @Query("SELECT * FROM edges WHERE fromHash = :fromHash")
    suspend fun edgesFrom(fromHash: Long): List<EdgeEntity>

    @Query("SELECT * FROM edges WHERE packageName = :packageName")
    suspend fun edgesForPackage(packageName: String): List<EdgeEntity>

    @Query("SELECT * FROM edges")
    suspend fun allEdges(): List<EdgeEntity>

    @Query("SELECT COUNT(*) FROM edges")
    suspend fun edgeCount(): Int

    @Query("DELETE FROM edges WHERE packageName = :packageName")
    suspend fun deleteEdgesForPackage(packageName: String)

    @Query("DELETE FROM edges WHERE fromHash IN (:hashes) OR toHash IN (:hashes)")
    suspend fun deleteEdgesTouching(hashes: List<Long>)

    @Query("DELETE FROM edges WHERE id IN (:ids)")
    suspend fun deleteEdges(ids: List<Long>)
}
