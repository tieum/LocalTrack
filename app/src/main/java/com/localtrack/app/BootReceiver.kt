package com.localtrack.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Restarts [TrackingService] after a reboot or an app update if the user had
 * tracking enabled — zero taps required.
 *
 * BOOT_COMPLETED is exempt from the Android 8+ background-start restriction, so
 * startForegroundService works directly. MY_PACKAGE_REPLACED is NOT exempt on
 * stock Android 12+, so we try anyway (some OEMs allow it) and, if blocked,
 * schedule an exact alarm a few seconds out: alarms fired via AlarmManager are
 * themselves a background-start exemption, so the alarm receiver can legally
 * start the foreground service. The nudge notification is only the last resort
 * if even scheduling fails.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        // Persist every decision into RingLog, even when the app UI never opens
        // after a reboot — that's exactly when we need the evidence. The build
        // marker rides along so device-log.txt tells us which APK was installed.
        RingLog.init(context)
        RingLog.add("boot chain: receiver fired (${intent.action}) — build $BUILD_MARKER")
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                if (!Prefs.get(context).trackingEnabled) {
                    RingLog.add("boot: skipped — tracking not armed")
                    return
                }
                RingLog.add("boot: tracking enabled → starting service")
                Log.i(TAG, "Restarting tracking after ${intent.action}")
                ContextCompat.startForegroundService(
                    context, Intent(context, TrackingService::class.java)
                )
            }

            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                if (!Prefs.get(context).trackingEnabled) {
                    RingLog.add("update: skipped — tracking not armed")
                    return
                }
                RingLog.add("update: tracking enabled → resuming")
                val started = tryStartTracking(context)
                if (started) RingLog.add("update: service started directly")
                else scheduleResumeAlarm(context)
            }

            ACTION_RESUME_TRACKING -> {
                // Fired by the exact alarm scheduled in MY_PACKAGE_REPLACED.
                if (!Prefs.get(context).trackingEnabled) {
                    RingLog.add("alarm: skipped — tracking not armed")
                    return
                }
                RingLog.add("alarm: resume fired → starting service")
                Log.i(TAG, "Alarm resume fired; starting tracking")
                tryStartTracking(context)
            }
        }
    }

    /** Starts [TrackingService]; returns false if the platform blocked it. */
    private fun tryStartTracking(context: Context): Boolean = try {
        ContextCompat.startForegroundService(
            context, Intent(context, TrackingService::class.java)
        )
        true
    } catch (e: Exception) {
        // Android 12+ throws SecurityException / IllegalStateException here.
        Log.w(TAG, "Direct start blocked (${e.javaClass.simpleName}); falling back to alarm", e)
        RingLog.add("direct start blocked (${e.javaClass.simpleName}) → trying alarm")
        false
    }

    companion object {
        private const val TAG = "BootReceiver"
        private const val NOTIFICATION_ID_UPDATE_NUDGE = 101
        const val ACTION_RESUME_TRACKING = "com.localtrack.app.action.RESUME_TRACKING"
        private const val RESUME_REQUEST_CODE = 102
        private const val RESUME_DELAY_MS = 3_000L

        /**
         * Exact alarms are a background-start exemption — whoever fires this receiver
         * may then legally start the foreground service. Public so [TrackingService]
         * can reuse it when its own foreground promotion is refused after boot.
         */
        fun scheduleResumeAlarm(context: Context, delayMs: Long = RESUME_DELAY_MS) {
            try {
                val pi = PendingIntent.getBroadcast(
                    context, RESUME_REQUEST_CODE,
                    Intent(context, BootReceiver::class.java).setAction(ACTION_RESUME_TRACKING),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT
                )
                val am = context.getSystemService(android.app.AlarmManager::class.java)
                am.setExactAndAllowWhileIdle(
                    android.app.AlarmManager.RTC_WAKEUP,
                    System.currentTimeMillis() + delayMs,
                    pi
                )
                Log.i(TAG, "Exact resume alarm scheduled in ${delayMs}ms")
                RingLog.add("resume: exact alarm set (+${delayMs / 1000}s)")
            } catch (e: Exception) {
                Log.e(TAG, "Could not schedule resume alarm; nudging user instead", e)
                RingLog.add("resume: alarm scheduling failed → nudge notification posted")
                notifyResumeRequired(context)
            }
        }

        private fun notifyResumeRequired(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            // Channel normally already exists (created by TrackingService); recreate to be safe.
            nm.createNotificationChannel(
                NotificationChannel(
                    TrackingService.CHANNEL_ID,
                    context.getString(R.string.tracking_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
            val openIntent = PendingIntent.getActivity(
                context, 0, context.packageManager.getLaunchIntentForPackage(context.packageName),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notification = NotificationCompat.Builder(context, TrackingService.CHANNEL_ID)
                .setChannelId(TrackingService.CHANNEL_ID)
                .setContentTitle(context.getString(R.string.app_name))
                .setContentText("App updated — tap to resume tracking")
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentIntent(openIntent)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIFICATION_ID_UPDATE_NUDGE, notification)
        }
    }
}