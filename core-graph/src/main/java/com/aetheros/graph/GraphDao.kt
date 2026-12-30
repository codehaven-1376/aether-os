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

    @Query("SELECT * FROM screens ORDER BY lastSeenMs DESC")
    suspend fun allScreens(): List<ScreenEntity>

    @Query("SELECT * FROM screens ORDER BY lastSeenMs DESC LIMIT :limit")
    suspend fun recentScreens(limit: Int): List<ScreenEntity>

    @Query("SELECT COUNT(*) FROM screens")
    suspend fun screenCount(): Int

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

    @Query("SELECT * FROM edges")
    suspend fun allEdges(): List<EdgeEntity>

    @Query("SELECT COUNT(*) FROM edges")
    suspend fun edgeCount(): Int

    @Query("DELETE FROM edges WHERE packageName = :packageName")
    suspend fun deleteEdgesForPackage(packageName: String)
}
