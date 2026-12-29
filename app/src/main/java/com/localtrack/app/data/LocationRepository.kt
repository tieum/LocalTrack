package com.localtrack.app.data

import android.content.Context
import kotlinx.coroutines.flow.Flow

/** Thin wrapper so the service and UI share one database instance. */
class LocationRepository private constructor(private val db: LocalTrackDatabase) {

    /** The single most recent fix, live-updating as new points arrive. */
    val latest: Flow<LocationPoint?> = db.locationPointDao().observeLatest()

    /** Insert a fix, then prune everything else — the table stays at 1 row forever. */
    suspend fun add(point: LocationPoint) {
        db.locationPointDao().insert(point)
        db.locationPointDao().pruneExceptLatest()
    }

    suspend fun deleteAll() = db.locationPointDao().deleteAll()

    companion object {
        @Volatile private var instance: LocationRepository? = null

        fun get(context: Context): LocationRepository =
            instance ?: synchronized(this) {
                instance ?: LocationRepository(LocalTrackDatabase.get(context))
                    .also { instance = it }
            }
    }
}