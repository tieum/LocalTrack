package com.localtrack.app.data

import android.content.Context
import kotlinx.coroutines.flow.Flow

/** Thin wrapper so the service and UI share one database instance. */
class LocationRepository private constructor(private val db: LocalTrackDatabase) {

    val points: Flow<List<LocationPoint>> = db.locationPointDao().observeAll()

    suspend fun add(point: LocationPoint) = db.locationPointDao().insert(point)

    suspend fun pointsBetween(start: Long, end: Long): List<LocationPoint> =
        db.locationPointDao().pointsBetween(start, end)

    companion object {
        @Volatile private var instance: LocationRepository? = null

        fun get(context: Context): LocationRepository =
            instance ?: synchronized(this) {
                instance ?: LocationRepository(LocalTrackDatabase.get(context))
                    .also { instance = it }
            }
    }
}