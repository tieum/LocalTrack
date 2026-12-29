package com.localtrack.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.localtrack.app.ble.TileGattClient
import com.localtrack.app.ble.TileScanner
import com.localtrack.app.data.TileStore

/**
 * Foreground service that scans for BLE advertisements and keeps an authenticated
 * GATT session with every registered Tile that has an auth key in range:
 *  - Auto-session: any ad from a key-having tile opens a session automatically
 *    (60 s backoff between retries), so a tile button press rings the phone
 *    without any prior tap in the app.
 *  - Tile -> phone: a button press (TDT click) makes the phone ring (alarm stream +
 *    vibration + heads-up notification with a Stop action).
 *  - Phone -> Tile: [ringTile] sends a TDG ring command to a specific tag.
 * Tiles without an auth key still show up as presence-only via the scan callback.
 */
class TileScanService : Service() {

    private val tiles by lazy { TileStore.get(this) }
    private val clients = mutableMapOf<String, TileGattClient>() // privateId -> client
    private var scanner: TileScanner? = null
    private val handler = Handler(Looper.getMainLooper())

    init { instance = this }

    // --- presence + ring state ---
    private val lastSeen = mutableMapOf<String, Long>() // privateId -> epoch ms
    private val pendingRing = mutableSetOf<String>() // privateIds awaiting Authenticated -> TDG send
    private val connecting = mutableSetOf<String>() // privateIds with a GATT client mid-handshake
    private val liveSessions = mutableSetOf<String>() // privateIds that finished AUTHENTICATE
    private val lastConnectAttempt = mutableMapOf<String, Long>() // privateId -> epoch ms (backoff)
    private val ringStatus = mutableMapOf<String, String>() // privateId -> human-readable status for the UI
    private var ringingTile: String? = null
    private var ringtone: Ringtone? = null
    private val notifManager by lazy { getSystemService(NotificationManager::class.java) }
    // Fallback only (12-29p): the notification's Stop action now uses a service
    // PendingIntent; this receiver stays for any legacy broadcast senders.
    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            RingLog.add("stop action received (broadcast)")
            stopRing()
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (!goForeground("Idle", null)) {
            // Android 12+ refuses foreground promotion from the background; don't crash-loop.
            stopSelf()
            return
        }
        // Android 14+ requires an export flag for non-system broadcasts; NOT_EXPORTED
        // because only this app sends ACTION_STOP_RING. Wrapped so a registration
        // failure can never take down service creation again (the receiver only
        // powers the notification's Stop action, not core scanning).
        runCatching {
            ContextCompat.registerReceiver(
                this, stopReceiver, IntentFilter(ACTION_STOP_RING),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }.onFailure { Log.w("TileScanService", "stop-receiver registration failed", it) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopRing()
                stopEverything()
                stopSelf()
                return START_NOT_STICKY
            }
            // 12-29p: the ring notification's Stop action now arrives here as an
            // explicit-component service intent. The service is guaranteed alive
            // while ringing, and a notification-tap PendingIntent is exempt from
            // background-start limits — no runtime receiver needed for delivery.
            ACTION_STOP_RING -> {
                RingLog.add("stop action received (service)")
                stopRing()
            }
            ACTION_RING -> {
                ensureScanning()
                intent.getStringExtra(EXTRA_PRIVATE_ID)?.let { ringTileById(it) }
            }
            // 12-29x: sent by MainActivity on every ON_RESUME (while armed). Tears the
            // scanner down and rebuilds it, which heals both failure modes behind the
            // "tiles show Away until Stop→Start" bug: One UI killing this service while
            // the app was closed (fresh instance → fresh scan) and the OS silently
            // stopping scan delivery under a still-alive scanner object.
            ACTION_REFRESH_SCAN -> {
                scanner?.stop()
                scanner = null
                ensureScanning()
            }
            // ACTION_START, or a plain intent from TrackingService / the system: just scan.
            else -> ensureScanning()
        }
        startWatchdog()
        return START_STICKY
    }

    // --- 12-29x scan watchdog ---
    // Periodic self-heal for when the app is NOT being opened: if the scanner object
    // vanished (BT toggled off/on, failed start) or has delivered zero results for
    // SCAN_SILENT_REBUILD_MS while the service is supposed to be scanning, rebuild it.
    // The check itself is two field reads on an already-alive process — no wake locks.

    private val watchdog = object : Runnable {
        override fun run() {
            val s = scanner
            if (s == null) {
                RingLog.add("watchdog: scanner missing — restarting scan")
                ensureScanning() // stopSelf()s itself if Bluetooth is off
            } else if (System.currentTimeMillis() - s.lastResultAt > SCAN_SILENT_REBUILD_MS) {
                RingLog.add("watchdog: no scan results for ${SCAN_SILENT_REBUILD_MS / 60000} min — rebuilding scanner")
                s.stop()
                scanner = null
                ensureScanning()
            }
            handler.postDelayed(this, WATCHDOG_INTERVAL_MS)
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
            goForeground("Bluetooth off", null)
            stopSelf()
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
        goForeground("Scanning", "Looking for registered Tile tags")
    }

    override fun onDestroy() {
        instance = null
        handler.removeCallbacks(watchdog) // 12-29x
        stopRing()
        runCatching { unregisterReceiver(stopReceiver) }
        stopEverything()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun stopEverything() {
        scanner?.stop()
        scanner = null
        clients.values.forEach { it.stop() }
        clients.clear()
        connecting.clear()
        liveSessions.clear()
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
            goForeground("No address", "${tile.name}: bring it in range once, then retry")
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
        createChannel(CH_RING, "Tile button ring", NotificationManager.IMPORTANCE_HIGH)
        // 12-29p: explicit-component service intent instead of an implicit broadcast —
        // the old getBroadcast(ACTION_STOP_RING) depended on a runtime receiver that
        // could fail to register (silently, via runCatching), so Stop taps went nowhere.
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, TileScanService::class.java).setAction(ACTION_STOP_RING),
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

    // ------------------------------------------------------- foreground notif

    /** Promotes to a foreground service; false when Android refuses (background start). */
    private fun goForeground(title: String, subtitle: String?): Boolean {
        createChannel(CH_MAIN, "Tile scanning", NotificationManager.IMPORTANCE_LOW)
        val intent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = NotificationCompat.Builder(this, CH_MAIN)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentTitle(title)
            .setContentText(subtitle ?: "Scanning for Tile tags")
            .setContentIntent(intent)
            .setOngoing(true)
            .build()
        return try {
            ServiceCompat.startForeground(
                this, NOTIF_ID, notification,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
            )
            true
        } catch (e: Exception) {
            Log.w(TAG, "Foreground promotion failed", e)
            false
        }
    }

    companion object {
        @Volatile private var instance: TileScanService? = null

        private const val TAG = "TileScanService"
        private const val NOTIF_ID = 42
        private const val CH_MAIN = "tile_scan_main"
        private const val CH_RING = "tile_ring"
        private const val RING_NOTIFICATION_ID = 43
        private const val RING_REPEAT_MS = 3000L
        private const val CONNECT_TIMEOUT_MS = 25_000L
        private const val RECONNECT_BACKOFF_MS = 60_000L // min gap between auto-connect attempts per tile

        // 12-29x scan watchdog: check every minute; rebuild the scanner if it has
        // delivered zero results (from any advertiser) for this long. A live BLE
        // environment always produces some ads, so silence = delivery died.
        private const val WATCHDOG_INTERVAL_MS = 60_000L
        private const val SCAN_SILENT_REBUILD_MS = 300_000L // 5 min

        const val ACTION_START = "com.localtrack.app.TILE_SCAN_START"
        const val ACTION_STOP = "com.localtrack.app.TILE_SCAN_STOP"
        const val ACTION_RING = "com.localtrack.app.TILE_SCAN_RING"
        const val ACTION_STOP_RING = "com.localtrack.app.TILE_STOP_RING"
        const val ACTION_REFRESH_SCAN = "com.localtrack.app.TILE_SCAN_REFRESH"
        const val EXTRA_PRIVATE_ID = "private_id"

        fun start(context: Context) {
            context.startForegroundService(
                Intent(context, TileScanService::class.java).setAction(ACTION_START)
            )
        }

        /** 12-29x: force a fresh scanner; sent by MainActivity on ON_RESUME while armed. */
        fun refreshScan(context: Context) {
            context.startForegroundService(
                Intent(context, TileScanService::class.java).setAction(ACTION_REFRESH_SCAN)
            )
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, TileScanService::class.java).setAction(ACTION_STOP)
            )
        }

        /** Ask the running service to ring the tile with this privateId. */
        fun ringTile(context: Context, privateId: String) {
            context.startForegroundService(
                Intent(context, TileScanService::class.java)
                    .setAction(ACTION_RING)
                    .putExtra(EXTRA_PRIVATE_ID, privateId)
            )
        }

        /** privateId -> last-seen epoch ms, polled by the UI for presence dots. */
        fun snapshot(): Map<String, Long> = instance?.lastSeen?.toMap() ?: emptyMap()

        /** Tile name -> ring-attempt status string, polled by the UI for feedback. */
        fun ringStatusSnapshot(): Map<String, String> = instance?.ringStatus?.toMap() ?: emptyMap()
    }
}