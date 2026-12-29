package com.localtrack.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface LocationPointDao {
    @Insert
    suspend fun insert(point: LocationPoint)

    /** Keep only the newest point — no history is retained. */
    @Query(
        "DELETE FROM location_points WHERE id != " +
            "(SELECT id FROM location_points ORDER BY timestamp DESC LIMIT 1)"
    )
    suspend fun pruneExceptLatest()

    @Query("SELECT * FROM location_points ORDER BY timestamp DESC LIMIT 1")
    fun observeLatest(): Flow<LocationPoint?>

    @Query("DELETE FROM location_points")
    suspend fun deleteAll()
}