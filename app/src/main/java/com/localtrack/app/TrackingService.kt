package com.localtrack.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.os.Build
import android.os.Looper
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.localtrack.app.data.LocationPoint
import com.localtrack.app.data.LocationRepository
import kotlinx.coroutines.launch
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Foreground service that continuously tracks location and persists points to Room.
 *
 * Stationary dedupe: a fix is only written when the phone moved more than
 * MIN_MOVE_METERS since the last recorded point, or MIN_INTERVAL_MS elapsed.
 */
class TrackingService : LifecycleService() {

    companion object {
        const val CHANNEL_ID = "tracking"
        private const val NOTIFICATION_ID = 1
        private const val MIN_MOVE_METERS = 20f
        private const val MIN_INTERVAL_MS = 10 * 60 * 1000L // 10 minutes
        const val UPDATES_INTERVAL_MS = 60_000L // request GPS every minute; dedupe on write
        const val TAG = "TrackingService"
        const val ACTION_STOP = "com.localtrack.app.STOP"

        @Volatile var isRunning: Boolean = false
            private set

        // The promotion retry counter lives in Prefs (persisted), not here — an
        // in-memory static reset every time the process died, so the alarm → fail
        // → alarm loop could outlive MAX_PROMOTE_RETRIES across restarts.
        private const val MAX_PROMOTE_RETRIES = 3
        private const val PROMOTE_RETRY_DELAY_MS = 5_000L
    }

    private lateinit var repository: LocationRepository
    private var fusedClient: com.google.android.gms.location.FusedLocationProviderClient? = null
    private var lastLat: Double? = null
    private var lastLon: Double? = null
    private var lastRecordedAt: Long = 0

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            for (location in result.locations) handleFix(location)
        }
    }

    override fun onCreate() {
        super.onCreate()
        RingLog.init(this) // persist log lines even when started without the UI
        repository = LocationRepository.get(this)
        createChannel()
        val prefs = Prefs.get(this)
        RingLog.add("service: TrackingService created (retries so far: ${prefs.promoteRetries})")
        try {
            startForegroundCompat()
        } catch (e: Exception) {
            // Android 12+ refuses foreground promotion when we were started from the
            // background right after boot/update, or while the device is still locked.
            // Log the exact reason into RingLog (visible in-app and persisted for
            // post-reboot reading), then retry via an exact alarm a few seconds out — by
            // then boot has usually settled and promotion succeeds. After
            // MAX_PROMOTE_RETRIES give up with a nudge instead of looping forever.
            prefs.promoteRetries++
            val detail = "${e.javaClass.simpleName}: ${e.message} @ " +
                java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                    .format(java.util.Date())
            RingLog.add("fg promote failed ($detail)")
            // Store separately from the ring buffer so it can never be flushed out
            // by BLE chatter before the user opens the app to read it.
            RingLog.recordPromoteFailure(detail)
            Log.w(TAG, "Foreground promotion failed; not starting tracking", e)
            if (prefs.promoteRetries < MAX_PROMOTE_RETRIES) {
                RingLog.add("promote retry #${prefs.promoteRetries} scheduled (+${PROMOTE_RETRY_DELAY_MS / 1000}s)")
                BootReceiver.scheduleResumeAlarm(this, PROMOTE_RETRY_DELAY_MS)
            } else {
                RingLog.add("promote gave up after $MAX_PROMOTE_RETRIES retries → nudge posted")
                notifyManualStartRequired(detail)
            }
            stopSelf()
            return
        }
        // Tracking is actually running now — any "couldn't resume" notification on
        // screen is stale from an earlier failure. Cancel it so it doesn't lie, and
        // annotate (not erase!) the stored failure with a recovery timestamp: the
        // old clear-on-success destroyed exactly the boot-failure evidence we need.
        val nm = getSystemService(NotificationManager::class.java)
        nm.cancel(NOTIFICATION_ID + 10) // manual-start nudge
        nm.cancel(101)                  // BootReceiver update nudge
        RingLog.markPromoteRecovered()
        prefs.promoteRetries = 0
        RingLog.add("fg promote OK — tracking running")
        isRunning = true
    }

    /** Plain heads-up notification when foreground tracking couldn't be started. */
    private fun notifyManualStartRequired(detail: String) {
        val openIntent = PendingIntent.getActivity(
            this, 0, packageManager.getLaunchIntentForPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            // Carry the exception class+message: the nudge itself becomes evidence
            // when it appears before any screenshot could be taken.
            .setContentText("Tracking couldn't resume — $detail")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID + 10, notification)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            Prefs.get(this).trackingEnabled = false
            stopService(Intent(this, TileScanService::class.java))
            stopSelf()
            return START_NOT_STICKY
        }
        // Persist intent so BootReceiver can restore tracking after a reboot.
        Prefs.get(this).trackingEnabled = true
        startLocationUpdates()
        androidx.core.content.ContextCompat.startForegroundService(
            this, Intent(this, TileScanService::class.java)
        )
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        fusedClient?.removeLocationUpdates(locationCallback)
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val stopIntent = PendingIntent.getService(
            this, 0,
            Intent(this, TrackingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.tracking_notification_text))
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.stop), stopIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startLocationUpdates() {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "No location permission; not starting updates")
            stopSelf()
            return
        }
        val client = fusedClient ?: LocationServices.getFusedLocationProviderClient(this)
            .also { fusedClient = it }

        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, UPDATES_INTERVAL_MS)
            .setMinUpdateIntervalMillis(UPDATES_INTERVAL_MS / 2)
            .build()

        client.requestLocationUpdates(request, locationCallback, Looper.getMainLooper())
    }

    private fun handleFix(location: Location) {
        val now = System.currentTimeMillis()
        val movedEnough = lastLat == null || lastLon == null ||
            distanceMeters(lastLat!!, lastLon!!, location.latitude, location.longitude) >= MIN_MOVE_METERS
        val intervalElapsed = now - lastRecordedAt >= MIN_INTERVAL_MS

        if (movedEnough || intervalElapsed) {
            lastLat = location.latitude
            lastLon = location.longitude
            lastRecordedAt = now
            lifecycleScope.launch {
                repository.add(
                    LocationPoint(
                        latitude = location.latitude,
                        longitude = location.longitude,
                        accuracyM = location.accuracy,
                        timestamp = now
                    )
                )
            }
        }
    }

    private fun createChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.tracking_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)
    }

    private fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
        // Equirectangular approximation — fine for the <1 km distances we care about.
        val r = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) *
            sin(dLon / 2) * sin(dLon / 2)
        return (r * 2 * atan2(sqrt(a), sqrt(1 - a))).toFloat()
    }

}