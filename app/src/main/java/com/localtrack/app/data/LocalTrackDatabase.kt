package com.localtrack.app.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(entities = [LocationPoint::class], version = 1, exportSchema = false)
abstract class LocalTrackDatabase : RoomDatabase() {
    abstract fun locationPointDao(): LocationPointDao

    companion object {
        @Volatile private var instance: LocalTrackDatabase? = null

        fun get(context: Context): LocalTrackDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    LocalTrackDatabase::class.java,
                    "localtrack.db"
                ).build().also { instance = it }
            }
    }
}