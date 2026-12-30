package com.localtrack.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.localtrack.app.ble.TileGattClient
import com.localtrack.app.ble.TileScanner
import com.localtrack.app.data.LocationPoint
import com.localtrack.app.data.LocationRepository
import com.localtrack.app.data.TileStore
import kotlinx.coroutines.launch
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The app's single foreground service (12-29y: merged with the old TileScanService
 * so only ONE permanent notification remains). It does two jobs:
 *
 *  1. Location tracking — continuously records fixes to Room, deduped when
 *     stationary (a fix is written only after MIN_MOVE_METERS of movement or
 *     MIN_INTERVAL_MS since the last recorded point).
 *  2. Tile BLE scanning + ringing — keeps an authenticated GATT session with
 *     every registered Tile that has an auth key in range:
 *     - Auto-session: any ad from a key-having tile opens a session automatically
 *       (60 s backoff between retries), so a tile button press rings the phone
 *       without any prior tap in the app.
 *     - Tile -> phone: a button press (TDT click) makes the phone ring (alarm
 *       stream + vibration + heads-up notification with a Stop action). The ring
 *       notification is transient — it disappears when the ring stops; the only
 *       PERMANENT notification is the static "Location + Tile scan running" one.
 *     - Phone -> Tile: [ringTile] sends a TDG ring command to a specific tag.
 *     Tiles without an auth key still show up as presence-only via the scan callback.
 *
 *  Battery tuning (12-30a / M6): BALANCED GPS priority with a 10-minute request
 *  interval, and idle authenticated GATT sessions are dropped after 10 minutes of
 *  no button press (they reconnect on the next advertisement).
 *
 *  Keep-alive (12-30b): One UI kills the whole process even when battery
 *  optimization is ignored — taking the foreground notification (and tile→phone
 *  ringing) with it. While armed, a 15-minute exact-alarm heartbeat
 *  ([BootReceiver.scheduleHeartbeat]) restarts the service if it was killed.
 */
class TrackingService : LifecycleService() {

    companion object {
        const val CHANNEL_ID = "tracking"
        private const val NOTIFICATION_ID = 1
        private const val MIN_MOVE_METERS = 20f
        private const val MIN_INTERVAL_MS = 10 * 60 * 1000L // 10 minutes
        // 12-30a (M6 battery tuning): BALANCED priority + a 10-minute request
        // interval instead of HIGH_ACCURACY/60 s. Storage is last-point-only with
        // dedupe anyway, so the only cost is a slightly staler "Last fix" dot.
        const val UPDATES_INTERVAL_MS = 600_000L // 10 minutes
        const val TAG = "TrackingService"
        const val ACTION_STOP = "com.localtrack.app.STOP"

        @Volatile var isRunning: Boolean = false
            private set

        // The promotion retry counter lives in Prefs (persisted), not here — an
        // in-memory static reset every time the process died, so the alarm → fail
        // → alarm loop could outlive MAX_PROMOTE_RETRIES across restarts.
        private const val MAX_PROMOTE_RETRIES = 3
        private const val PROMOTE_RETRY_DELAY_MS = 5_000L

        @Volatile private var instance: TrackingService? = null

        // --- BLE / ring constants (moved in from TileScanService, 12-29y) ---
        private const val CH_RING = "tile_ring"
        private const val RING_NOTIFICATION_ID = 43
        private const val RING_REPEAT_MS = 3000L
        private const val CONNECT_TIMEOUT_MS = 25_000L
        private const val RECONNECT_BACKOFF_MS = 60_000L // min gap between auto-connect attempts per tile

        // Scan watchdog: check every minute; rebuild the scanner if it has
        // delivered zero results (from any advertiser) for this long. A live BLE
        // environment always produces some ads, so silence = delivery died.
        private const val WATCHDOG_INTERVAL_MS = 60_000L
        private const val SCAN_SILENT_REBUILD_MS = 300_000L // 5 min

        // 12-30a (M6 battery tuning): an authenticated session with no click for
        // this long is torn down to save tile battery. The next ad reopens it via
        // the normal backoff path; a press during reconnect queues via pendingRing.
        private const val IDLE_SESSION_DROP_MS = 600_000L // 10 min

        const val ACTION_RING = "com.localtrack.app.TILE_SCAN_RING"
        const val ACTION_STOP_RING = "com.localtrack.app.TILE_STOP_RING"
        const val ACTION_REFRESH_SCAN = "com.localtrack.app.TILE_SCAN_REFRESH"
        private const val EXTRA_PRIVATE_ID = "private_id"

        /** Force a fresh scanner; sent by MainActivity on ON_RESUME while armed. */
        fun refreshScan(context: Context) {
            context.startForegroundService(
                Intent(context, TrackingService::class.java).setAction(ACTION_REFRESH_SCAN)
            )
        }

        /** Ask the running service to ring the tile with this privateId. */
        fun ringTile(context: Context, privateId: String) {
            context.startForegroundService(
                Intent(context, TrackingService::class.java)
                    .setAction(ACTION_RING)
                    .putExtra(EXTRA_PRIVATE_ID, privateId)
            )
        }

        /** privateId -> last-seen epoch ms, polled by the UI for presence dots. */
        fun snapshot(): Map<String, Long> = instance?.lastSeen?.toMap() ?: emptyMap()

        /** Tile name -> ring-attempt status string, polled by the UI for feedback. */
        fun ringStatusSnapshot(): Map<String, String> = instance?.ringStatus?.toMap() ?: emptyMap()
    }

    // --- location state ---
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

    // --- BLE / ring state (moved in from TileScanService, 12-29y) ---
    private val tiles by lazy { TileStore.get(this) }
    private val clients = mutableMapOf<String, TileGattClient>() // privateId -> client
    private var scanner: TileScanner? = null
    private val handler = Handler(Looper.getMainLooper())

    private val lastSeen = mutableMapOf<String, Long>() // privateId -> epoch ms
    private val pendingRing = mutableSetOf<String>() // privateIds awaiting Authenticated -> TDG send
    private val connecting = mutableSetOf<String>() // privateIds with a GATT client mid-handshake
    private val liveSessions = mutableSetOf<String>() // privateIds that finished AUTHENTICATE
    private val lastSessionActivity = mutableMapOf<String, Long>() // privateId -> epoch ms (idle-drop check)
    private val lastConnectAttempt = mutableMapOf<String, Long>() // privateId -> epoch ms (backoff)
    private val ringStatus = mutableMapOf<String, String>() // privateId -> human-readable status for the UI
    private var ringingTile: String? = null
    private var ringtone: Ringtone? = null
    private val notifManager by lazy { getSystemService(NotificationManager::class.java) }

    override fun onCreate() {
        super.onCreate()
        instance = this
        RingLog.init(this) // persist log lines even when started without the UI
        repository = LocationRepository.get(this)
        createChannel(CHANNEL_ID, getString(R.string.tracking_channel_name), NotificationManager.IMPORTANCE_LOW)
        createChannel(CH_RING, "Tile button ring", NotificationManager.IMPORTANCE_HIGH)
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
        when (intent?.action) {
            ACTION_STOP -> {
                Prefs.get(this).trackingEnabled = false
                BootReceiver.cancelHeartbeat(this) // disarm the keep-alive chain too
                stopRing()
                stopEverything()
                stopSelf()
                return START_NOT_STICKY
            }
            // The ring notification's Stop action arrives here as an explicit-component
            // service intent. The service is guaranteed alive while ringing, and a
            // notification-tap PendingIntent is exempt from background-start limits.
            ACTION_STOP_RING -> {
                RingLog.add("stop action received (service)")
                stopRing()
            }
            ACTION_RING -> {
                ensureScanning()
                intent.getStringExtra(EXTRA_PRIVATE_ID)?.let { ringTileById(it) }
            }
            // Sent by MainActivity on every ON_RESUME (while armed). Tears the scanner
            // down and rebuilds it, which heals both failure modes behind the "tiles
            // show Away until Stop→Start" bug: One UI killing the process while the app
            // was closed (fresh instance → fresh scan) and the OS silently stopping scan
            // delivery under a still-alive scanner object.
            ACTION_REFRESH_SCAN -> {
                scanner?.stop()
                scanner = null
                ensureScanning()
            }
            // Plain start intent (Start button, BootReceiver, system restart): track + scan.
            else -> {
                Prefs.get(this).trackingEnabled = true
                startLocationUpdates()
                ensureScanning()
            }
        }
        // 12-30b keep-alive: arm the heartbeat chain on every non-stop intent so a
        // One UI process kill is recovered within ~15 min without opening the app.
        if (intent?.action != ACTION_STOP) {
            BootReceiver.scheduleHeartbeat(this)
        }
        startWatchdog()
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        instance = null
        handler.removeCallbacks(watchdog)
        stopRing()
        stopEverything()
        fusedClient?.removeLocationUpdates(locationCallback)
        super.onDestroy()
    }

    // --- foreground notification (single, static text) ---

    private fun startForegroundCompat() {
        val stopIntent = PendingIntent.getService(
            this, 0,
            Intent(this, TrackingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            // Static text — deliberately NOT live-updating (12-29y): one calm line
            // that says the service does both jobs, nothing flickers.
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

    // --- location tracking ---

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

        // BALANCED lets the fused provider lean on network/cell-assisted fixes
        // instead of keeping the GNSS chip hot (M6 battery tuning).
        val request = LocationRequest.Builder(Priority.PRIORITY_BALANCED_POWER_ACCURACY, UPDATES_INTERVAL_MS)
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

    // --- BLE scanning (moved in from TileScanService, 12-29y) ---

    // Periodic self-heal for when the app is NOT being opened: if the scanner object
    // vanished (BT toggled off/on, failed start) or has delivered zero results for
    // SCAN_SILENT_REBUILD_MS while the service is supposed to be scanning, rebuild it.
    // The check itself is two field reads on an already-alive process — no wake locks.
    private val watchdog = object : Runnable {
        override fun run() {
            val s = scanner
            if (s == null) {
                RingLog.add("watchdog: scanner missing — restarting scan")
                ensureScanning() // logs and gives up quietly if Bluetooth is off
            } else if (System.currentTimeMillis() - s.lastResultAt > SCAN_SILENT_REBUILD_MS) {
                RingLog.add("watchdog: no scan results for ${SCAN_SILENT_REBUILD_MS / 60000} min — rebuilding scanner")
                s.stop()
                scanner = null
                ensureScanning()
            }
            dropIdleSessions()
            handler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    /**
     * M6 battery tuning: tear down authenticated sessions that haven't seen a click
     * for IDLE_SESSION_DROP_MS. Held GATT connections drain the TILE's battery and
     * pause its FEED advertising; dropping them costs only a few seconds of
     * reconnect latency on the next press (pendingRing queues rings mid-handshake).
     */
    private fun dropIdleSessions() {
        val now = System.currentTimeMillis()
        for (privateId in liveSessions.toList()) {
            val idleFor = now - (lastSessionActivity[privateId] ?: now)
            if (idleFor >= IDLE_SESSION_DROP_MS) {
                val tile = tiles.tiles().firstOrNull { it.privateId == privateId } ?: continue
                clients[privateId]?.stop()
                dropSession(tile, "idle ${idleFor / 60000} min — session dropped to save battery (reconnects on next press)")
            }
        }
    }

    private fun startWatchdog() {
        handler.removeCallbacks(watchdog)
        handler.postDelayed(watchdog, WATCHDOG_INTERVAL_MS)
    }

    /** Starts BLE scanning if Bluetooth is on and we're not already scanning. */
    private fun ensureScanning() {
        if (scanner != null) return
        val adapter = (getSystemService(BluetoothManager::class.java))?.adapter
        @SuppressLint("MissingPermission") // BLUETOOTH_CONNECT granted by caller flow
        if (adapter == null || !adapter.isEnabled) {
            // Unlike the old standalone TileScanService, do NOT stopSelf() here:
            // location tracking must keep running even with Bluetooth off. The
            // watchdog retries every minute, so scanning resumes when BT returns.
            RingLog.add("scan skipped: Bluetooth is off")
            return
        }
        scanner = TileScanner(this) { privateId, mac, rssi ->
            lastSeen[privateId] = System.currentTimeMillis()
            // Learn the connect address for tiles we can ring (privateId != MAC).
            val tile = tiles.tiles().firstOrNull { it.privateId == privateId }
            if (tile != null && !tile.authKey.isNullOrBlank()) {
                if (tile.mac != mac) {
                    Log.d(TAG, "learned MAC $mac for ${tile.name}")
                    tiles.setMac(privateId, mac)
                }
                // Auto-session: any ad from a key-having tile without a live session
                // starts the handshake, so a button press rings the phone with no tap.
                handler.post { maybeAutoConnect(tile.privateId) }
            }
        }.apply { start() }
    }

    private fun stopEverything() {
        scanner?.stop()
        scanner = null
        clients.values.forEach { it.stop() }
        clients.clear()
        connecting.clear()
        liveSessions.clear()
        lastSessionActivity.clear()
        pendingRing.clear()
        lastConnectAttempt.clear()
    }

    /** Auto-connect path: called on every ad from a key-having tile (main thread). */
    private fun maybeAutoConnect(privateId: String) {
        if (clients.containsKey(privateId) || connecting.contains(privateId)) return
        val last = lastConnectAttempt[privateId] ?: 0L
        if (System.currentTimeMillis() - last < RECONNECT_BACKOFF_MS) return // cooling down after a drop
        // Stamp the attempt even if validation below fails, so bad-key/no-MAC tiles
        // don't retry (and log) on every single advertisement.
        lastConnectAttempt[privateId] = System.currentTimeMillis()
        val tile = tiles.tiles().firstOrNull { it.privateId == privateId } ?: return
        ensureSession(tile)
    }

    /**
     * Opens (or reuses) an authenticated GATT session for [tile]. Returns false only when
     * the tile can't be connected to yet (no MAC / bad key). When [ringWhenReady] is set,
     * a TDG ring command goes out as soon as AUTHENTICATE completes.
     */
    private fun ensureSession(tile: com.localtrack.app.data.RegisteredTile, ringWhenReady: Boolean = false): Boolean {
        if (clients.containsKey(tile.privateId) || connecting.contains(tile.privateId)) return true
        val mac = tile.mac
        if (mac.isNullOrBlank()) {
            Log.w(TAG, "no MAC known for ${tile.name} yet — bring it in range so the scan can learn it")
            ringStatus[tile.name] = "no MAC learned yet — keep scanning until an ad arrives"
            return false
        }
        @SuppressLint("MissingPermission") // BLUETOOTH_CONNECT granted by caller flow
        val device = (getSystemService(BluetoothManager::class.java))?.adapter
            ?.getRemoteDevice(mac) ?: run {
                Log.w(TAG, "cannot resolve BLE device for $mac")
                ringStatus[tile.name] = "bad MAC '$mac'"
                return false
            }
        val key = decodeSecret(tile.authKey!!) ?: run {
            Log.w(TAG, "${tile.name}: auth key is neither valid hex nor base64")
            ringStatus[tile.name] = "auth key invalid"
            return false
        }
        val expectedTdt = tile.expectedTdt?.let { decodeSecret(it) }

        handler.post {
            if (clients.containsKey(tile.privateId) || connecting.contains(tile.privateId)) return@post
            ringStatus[tile.name] = "connecting to $mac…"
            lastConnectAttempt[tile.privateId] = System.currentTimeMillis()
            connecting += tile.privateId
            RingLog.add("session: ${tile.name} → connecting to $mac…")
            if (ringWhenReady) pendingRing += tile.privateId
            clients[tile.privateId] = TileGattClient(
                this, device, key, expectedTdt
            ) { event -> handleEvent(tile, event) }.apply { start() }
            // connectGatt can hang forever (no status callback on some stacks); give up visibly.
            handler.postDelayed({
                if (connecting.remove(tile.privateId)) {
                    pendingRing.remove(tile.privateId)
                    clients.remove(tile.privateId)?.stop()
                    ringStatus[tile.name] = "timed out connecting to $mac"
                    RingLog.add("connect timeout: ${tile.name} — retry in ${RECONNECT_BACKOFF_MS / 1000}s")
                }
            }, CONNECT_TIMEOUT_MS)
        }
        return true
    }

    /** Manual "Ring" button: ring the tile with [privateId], connecting first if needed. */
    private fun ringTileById(privateId: String) {
        val tile = tiles.tiles().firstOrNull { it.privateId.equals(privateId, ignoreCase = true) }
        if (tile == null || tile.authKey.isNullOrBlank()) {
            Log.w(TAG, "ring requested for unknown/keyless tile $privateId")
            return
        }
        ringStatus[tile.name] = "requested"
        if (liveSessions.contains(tile.privateId)) {
            // Session already authenticated — fire the ring command immediately.
            ringStatus[tile.name] = "ring sent"
            RingLog.add("manual ring: ${tile.name} → ring(5) on live session")
            clients[tile.privateId]?.ring(5)
            return
        }
        handler.post {
            if (clients.containsKey(tile.privateId) || connecting.contains(tile.privateId)) {
                // Handshake already in flight — ring as soon as it authenticates.
                pendingRing += tile.privateId
                ringStatus[tile.name] = "session connecting — ring queued"
            } else {
                ensureSession(tile, ringWhenReady = true)
            }
        }
    }

    private fun handleEvent(tile: com.localtrack.app.data.RegisteredTile, event: TileGattClient.Event) {
        Log.i(TAG, "gatt ${tile.name}: $event")
        when (event) {
            is TileGattClient.Event.Authenticated -> handler.post {
                // A held connection pauses FEED advertising — count it as in range so the
                // map dot stays green instead of going stale.
                lastSeen[tile.privateId] = System.currentTimeMillis()
                connecting.remove(tile.privateId)
                liveSessions += tile.privateId
                lastSessionActivity[tile.privateId] = System.currentTimeMillis()
                if (pendingRing.remove(tile.privateId)) {
                    ringStatus[tile.name] = "authenticated — sending ring command"
                    RingLog.add("Authenticated for ${tile.name} → sending ring(5)")
                    clients[tile.privateId]?.ring(5)
                } else {
                    ringStatus[tile.name] = "session live (tile button presses will ring the phone)"
                    RingLog.add("auto-session: ${tile.name} LIVE — presses will ring the phone")
                }
            }
            is TileGattClient.Event.TdtClick -> handler.post {
                lastSeen[tile.privateId] = System.currentTimeMillis() // proof of life while connected
                lastSessionActivity[tile.privateId] = System.currentTimeMillis()
                RingLog.add("TdtClick(${event.double}) from ${tile.name} → RING!")
                startRing(tile.name) // single or double click both ring
            }
            is TileGattClient.Event.Failed -> handler.post {
                dropSession(tile, "failed: ${event.message}")
            }
            is TileGattClient.Event.Disconnected -> handler.post {
                val wasMidHandshake = pendingRing.contains(tile.privateId)
                dropSession(tile, if (wasMidHandshake) "disconnected before handshake finished" else "session dropped")
            }
            else -> Unit
        }
    }

    /** Removes a dead client; ads arriving afterwards trigger a backoff-limited retry. */
    private fun dropSession(tile: com.localtrack.app.data.RegisteredTile, status: String) {
        clients.remove(tile.privateId)
        connecting.remove(tile.privateId)
        liveSessions.remove(tile.privateId)
        pendingRing.remove(tile.privateId)
        ringStatus[tile.name] = status
        RingLog.add("${tile.name}: $status — auto-retry in ${RECONNECT_BACKOFF_MS / 1000}s")
    }

    /** Accepts hex (even length) or base64; returns null if neither decodes. */
    private fun decodeSecret(raw: String): ByteArray? {
        val s = raw.trim().replace(Regex("\\s"), "")
        return runCatching {
            if (s.isNotEmpty() && s.length % 2 == 0 && s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            } else {
                android.util.Base64.decode(s, android.util.Base64.DEFAULT)
            }
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    // ------------------------------------------------------------------ ring

    private fun startRing(tileName: String) {
        if (ringingTile != null) return // already ringing; ignore extra clicks
        ringingTile = tileName
        Log.i(TAG, "RING! button pressed on $tileName")

        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        ringtone = RingtoneManager.getRingtone(this, uri)?.apply {
            // Alarm usage plays even in silent/DND mode (API 28+; stream type fallback below).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            } else {
                @Suppress("DEPRECATION")
                streamType = android.media.AudioManager.STREAM_ALARM
            }
            play()
        }
        startVibration()
        showRingNotification(tileName)
        handler.postDelayed(ringRepeat, RING_REPEAT_MS)
    }

    private val ringRepeat = object : Runnable {
        override fun run() {
            if (ringingTile == null) return
            val rt = ringtone
            if (rt != null && !rt.isPlaying) rt.play()
            handler.postDelayed(this, RING_REPEAT_MS)
        }
    }

    private fun stopRing() {
        if (ringingTile == null) {
            RingLog.add("stopRing: nothing was ringing")
            return
        }
        ringingTile = null
        handler.removeCallbacks(ringRepeat)
        ringtone?.stop()
        ringtone = null
        vibrator().cancel()
        notifManager.cancel(RING_NOTIFICATION_ID)
        RingLog.add("ring stopped")
    }

    private fun vibrator(): android.os.Vibrator {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = getSystemService(android.os.VibratorManager::class.java)
            return vm?.defaultVibrator ?: @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as android.os.Vibrator
        }
        @Suppress("DEPRECATION")
        return getSystemService(Context.VIBRATOR_SERVICE) as android.os.Vibrator
    }

    private fun startVibration() {
        val v = vibrator()
        if (!v.hasVibrator()) return
        // Waveform repeating from index 1: off-on-off ... forever until cancel().
        v.vibrate(android.os.VibrationEffect.createWaveform(longArrayOf(0, 600, 400), 0))
    }

    private fun showRingNotification(tileName: String) {
        // Transient notification (own channel): shown only while the phone is
        // actively ringing, with its own Stop action; gone when the ring stops.
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, TrackingService::class.java).setAction(ACTION_STOP_RING),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val tapIntent = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CH_RING)
            .setSmallIcon(android.R.drawable.ic_menu_call)
            .setContentTitle("Tile button pressed")
            .setContentText("$tileName is looking for you")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(true)
            .setContentIntent(tapIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .build()
        notifManager.notify(RING_NOTIFICATION_ID, notification)
        RingLog.add("ring notification shown (Stop action attached)")
    }

    private fun createChannel(id: String, name: String, importance: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(id, name, importance)
            notifManager.createNotificationChannel(channel)
        }
    }
}