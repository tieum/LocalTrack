package com.localtrack.app

import android.content.Context

/** Simple key-value store for settings that must survive process death (e.g. boot restart). */
class Prefs private constructor(context: Context) {

    private val sp = context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    /** True while the user wants tracking on; used by BootReceiver to restore after reboot. */
    var trackingEnabled: Boolean
        get() = sp.getBoolean(KEY_TRACKING_ENABLED, false)
        set(value) = sp.edit().putBoolean(KEY_TRACKING_ENABLED, value).apply()

    /**
     * Consecutive foreground-promotion failures. Persisted so the 3-attempt cap
     * survives process death: without it each killed service instance reset the
     * counter and the alarm → fail → alarm loop could run forever.
     */
    var promoteRetries: Int
        get() = sp.getInt(KEY_PROMOTE_RETRIES, 0)
        set(value) = sp.edit().putInt(KEY_PROMOTE_RETRIES, value).apply()

    /** True once the "Allow all the time" dialog has been shown — never nag twice. */
    var bgLocPrompted: Boolean
        get() = sp.getBoolean(KEY_BG_LOC_PROMPTED, false)
        set(value) = sp.edit().putBoolean(KEY_BG_LOC_PROMPTED, value).apply()

    /**
     * True once the one-time cleanup of historical GPS points has run. Early builds
     * stored every fix forever; from 12-29w only the last known position is kept.
     */
    var locationHistoryWiped: Boolean
        get() = sp.getBoolean(KEY_LOCATION_HISTORY_WIPED, false)
        set(value) = sp.edit().putBoolean(KEY_LOCATION_HISTORY_WIPED, value).apply()

    companion object {
        private const val NAME = "localtrack_prefs"
        private const val KEY_TRACKING_ENABLED = "tracking_enabled"
        private const val KEY_PROMOTE_RETRIES = "promote_retries"
        private const val KEY_BG_LOC_PROMPTED = "bg_loc_prompted"
        private const val KEY_LOCATION_HISTORY_WIPED = "location_history_wiped"

        @Volatile private var instance: Prefs? = null

        fun get(context: Context): Prefs =
            instance ?: synchronized(this) {
                instance ?: Prefs(context).also { instance = it }
            }
    }
}