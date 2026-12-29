package com.localtrack.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface LocationPointDao {
    @Insert
    suspend fun insert(point: LocationPoint)

    @Query("SELECT * FROM location_points ORDER BY timestamp ASC")
    fun observeAll(): Flow<List<LocationPoint>>

    @Query("SELECT latitude, longitude FROM location_points ORDER BY timestamp DESC LIMIT 1")
    suspend fun lastPoint(): LastPoint?

    @Query("SELECT * FROM location_points WHERE timestamp BETWEEN :start AND :end ORDER BY timestamp ASC")
    suspend fun pointsBetween(start: Long, end: Long): List<LocationPoint>
}

/** Projection of just the coordinates of the most recent point. */
data class LastPoint(val latitude: Double, val longitude: Double)