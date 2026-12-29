package com.localtrack.app

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Captures uncaught exceptions into filesDir/crash.log so the stack trace can be
 * inspected later from the app UI (no adb needed). The handler chains to the
 * previous one, so Android's normal "app keeps stopping" behaviour is preserved.
 */
object CrashReporter {

    private const val FILE_NAME = "crash.log"

    /** Installs the handler; safe to call once per process from Application.onCreate. */
    fun install(context: Context) {
        val file = File(context.filesDir, FILE_NAME)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                // Full trace incl. "Caused by:" chain — toString() alone hides the real cause.
                file.appendText("--- crash on ${thread.name} at $stamp ---\n${Log.getStackTraceString(error)}\n")
            } catch (_: Throwable) {
                // If even logging fails there is nothing more we can do.
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /** The saved crash log, or null when the app has not crashed (or was cleared). */
    fun readCrashLog(context: Context): String? {
        val file = File(context.filesDir, FILE_NAME)
        return if (file.exists() && file.length() > 0) file.readText() else null
    }

    fun clear(context: Context) {
        File(context.filesDir, FILE_NAME).delete()
    }
}