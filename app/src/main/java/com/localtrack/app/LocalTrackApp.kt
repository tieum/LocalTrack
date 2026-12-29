package com.localtrack.app

import android.app.Application
import com.localtrack.app.data.LocationRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Installs the crash handler for every process (UI + services) as early as possible. */
class LocalTrackApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashReporter.install(this)

        // One-time cleanup: early builds stored every GPS fix forever. Wipe all
        // history rows once so only the last known position remains on the phone.
        val prefs = Prefs.get(this)
        if (!prefs.locationHistoryWiped) {
            CoroutineScope(Dispatchers.IO).launch {
                LocationRepository.get(this@LocalTrackApp).deleteAll()
                prefs.locationHistoryWiped = true
            }
        }
    }
}