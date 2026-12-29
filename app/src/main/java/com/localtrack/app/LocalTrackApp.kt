package com.localtrack.app

import android.app.Application

/** Installs the crash handler for every process (UI + services) as early as possible. */
class LocalTrackApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashReporter.install(this)
    }
}