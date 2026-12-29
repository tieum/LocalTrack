package com.localtrack.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Surface
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember

import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.localtrack.app.ble.TileScanner
import com.localtrack.app.data.LocationPoint
import com.localtrack.app.data.LocationRepository
import com.localtrack.app.data.RegisteredTile
import com.localtrack.app.data.TileStore
import com.localtrack.app.ui.TrackMap
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.osmdroid.config.Configuration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * On-screen BLE event log — lets us diagnose ring issues from a screenshot, no adb needed.
 * Persisted to SharedPreferences so evidence survives app restarts and reboots: after a
 * test reboot we can open the app and still see what BootReceiver decided.
 */
object RingLog {
    private const val PREFS_NAME = "ringlog"
    private const val KEY_LINES = "lines"
    private const val KEY_EVENTS = "events"
    private const val KEY_LAST_FAILURE = "last_promote_failure"
    private const val MAX_LINES = 40
    private const val MAX_EVENTS = 60

    // Per-frame BLE chatter is noisy and gets flushed from the persisted log within
    // seconds — it stays in memory only. Everything else (boot decisions, promotion
    // failures, session state) persists so evidence survives reboots.
    private val NOISE_PREFIXES = listOf("notify raw(", "parsed: ", "feed ")

    private var appContext: Context? = null
    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines
    // Separate persisted lane for high-value events (boot chain, promotion
    // failures/recoveries, session state). Immune to eviction by BLE chatter and
    // capped independently, so the boot evidence is still readable after a reboot.
    private val _events = MutableStateFlow<List<String>>(emptyList())
    val events: StateFlow<List<String>> = _events

    /** Loads the persisted lines; idempotent, safe to call from any component. */
    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        _lines.value = prefs.getString(KEY_LINES, "").orEmpty()
            .split("\n").filter { it.isNotEmpty() }.takeLast(MAX_LINES)
        _events.value = prefs.getString(KEY_EVENTS, "").orEmpty()
            .split("\n").filter { it.isNotEmpty() }.takeLast(MAX_EVENTS)
    }

    fun add(line: String) {
        Log.d("RingDebug", line)
        val next = (_lines.value + line).takeLast(MAX_LINES)
        _lines.value = next
        // Persist only high-value events. Per-frame chatter would evict the boot/
        // promotion evidence within seconds — the whole point of persisting is to
        // still be able to read it after a reboot.
        if (NOISE_PREFIXES.any { line.startsWith(it) }) return
        val prefs = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs?.edit()?.putString(
            KEY_LINES,
            next.filterNot { l -> NOISE_PREFIXES.any { l.startsWith(it) } }.joinToString("\n")
        )?.apply()
        // Event lane: every non-noise line also lands here, persisted with its own cap.
        val events = (_events.value + line).takeLast(MAX_EVENTS)
        _events.value = events
        prefs?.edit()?.putString(KEY_EVENTS, events.joinToString("\n"))?.apply()
    }

    /** Records the most recent foreground-promotion failure so Diagnostics can show it. */
    fun recordPromoteFailure(detail: String) {
        appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.edit()?.putString(KEY_LAST_FAILURE, detail)?.apply()
    }

    /** The last promote-failure detail, or null if promotion has never failed. */
    fun lastPromoteFailure(): String? =
        appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.getString(KEY_LAST_FAILURE, null)

    /**
     * Promotion succeeded: annotate the stored failure with a recovery timestamp
     * instead of erasing it. The old clear-on-success logic destroyed exactly the
     * evidence we needed ("failure at boot → recovered when app opened"). A newer
     * failure overwrites this record via [recordPromoteFailure].
     */
    fun markPromoteRecovered() {
        val prefs = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) ?: return
        val existing = prefs.getString(KEY_LAST_FAILURE, null) ?: return
        if (existing.endsWith("recovered")) return // already annotated
        val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date())
        prefs.edit().putString(KEY_LAST_FAILURE, "$existing (recovered at $stamp)").apply()
    }

    /** Wipes all diagnostic evidence: both log lanes and the stored promote failure. */
    fun clear() {
        _lines.value = emptyList()
        _events.value = emptyList()
        appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.edit()
            ?.remove(KEY_LINES)
            ?.remove(KEY_EVENTS)
            ?.remove(KEY_LAST_FAILURE)
            ?.apply()
    }
}

/** Build marker so one screenshot tells us which build is installed. */
const val BUILD_MARKER = "12-29v"

class MainActivity : ComponentActivity() {

    // Once permissions are in place, tracking starts by itself — the user never has
    // to find the Start button. `force` covers the first-launch grant, where
    // trackingEnabled is still false because nothing was ever started before.
    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            autoStartIfNeeded(force = true)
            promptBackgroundLocationOnce()
        }

    // "Allow all the time" request, fired only after ACCESS_FINE_LOCATION is granted
    // (Android 10+ requires foreground-only first). Without background location the
    // boot-time FGS promotion is refused: fine location is a foreground-only
    // permission and we're not eligible while running in the background.
    private val backgroundLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            RingLog.add("bg-location prompt result: ${if (granted) "ALLOWED" else "denied"}")
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // OSMDroid needs a user agent and its config loaded before any MapView.
        Configuration.getInstance().apply {
            load(this@MainActivity, getSharedPreferences("osmdroid", Context.MODE_PRIVATE))
            userAgentValue = packageName
        }
        RingLog.init(this) // restore the persisted log before anything can append to it
        requestPermissionsIfNeeded()
        promptBackgroundLocationOnce()
        autoStartIfNeeded()

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    MainScreen()
                }
            }
        }
    }

    private fun requestPermissionsIfNeeded() {
        val needed = buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isNotEmpty()) permissionLauncher.launch(needed.toTypedArray())
    }

    private fun granted(p: String): Boolean =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    /**
     * One-time "Allow all the time" request. Only fires once fine location is
     * already granted (the system refuses a background-only prompt otherwise) and
     * only once ever — the Diagnostics section keeps a manual button for re-tries.
     */
    private fun promptBackgroundLocationOnce() {
        val prefs = Prefs.get(this)
        if (prefs.bgLocPrompted) return
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) return // wait for the first grant
        if (granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
            prefs.bgLocPrompted = true
            return
        }
        prefs.bgLocPrompted = true
        RingLog.add("ui: requesting background location (needed for boot-time resume)")
        backgroundLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
    }

    /** Manual re-trigger from Diagnostics — ignores the one-time flag. */
    fun requestBackgroundLocation() {
        RingLog.add("ui: manual background-location request")
        backgroundLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
    }

    /**
     * Permissions the tracking stack actually needs to scan. POST_NOTIFICATIONS is
     * deliberately NOT required: without it the foreground service still runs (the
     * notification is just invisible), so gating on it silently killed auto-start.
     */
    private fun hasRequiredPermissions(): Boolean {
        return granted(Manifest.permission.ACCESS_FINE_LOCATION) &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                (granted(Manifest.permission.BLUETOOTH_SCAN) &&
                    granted(Manifest.permission.BLUETOOTH_CONNECT)))
    }

    /** True when the app may post notifications (Android 13+ runtime permission). */
    private fun notificationsAllowed(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            granted(Manifest.permission.POST_NOTIFICATIONS)

    /**
     * Why auto-start cannot fire right now, or null when tracking is running /
     * would start. Shown in the header and logged on every skip, so a single
     * screenshot identifies the gate instead of guessing.
     */
    fun autoStartBlockReason(force: Boolean = false): String? {
        if (TrackingService.isRunning) return null
        if (!hasRequiredPermissions()) {
            val missing = buildList {
                if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) add("LOCATION")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    if (!granted(Manifest.permission.BLUETOOTH_SCAN)) add("BLUETOOTH_SCAN")
                    if (!granted(Manifest.permission.BLUETOOTH_CONNECT)) add("BLUETOOTH_CONNECT")
                }
            }
            return "permissions missing (${missing.joinToString()})"
        }
        if (!force && !Prefs.get(this).trackingEnabled) {
            return "tracking not enabled — tap Start once to arm auto-start"
        }
        return null
    }

    /**
     * Starts [TrackingService] without a button tap, when it is safe to do so:
     * permissions granted and either the user previously enabled tracking
     * (trackingEnabled) or `force` (just granted permissions on first launch).
     * An explicit Stop sets trackingEnabled=false, so reopening the app then
     * does NOT resurrect tracking against the user's wish.
     */
    private fun autoStartIfNeeded(force: Boolean = false) {
        if (TrackingService.isRunning) return
        val blocked = autoStartBlockReason(force)
        if (blocked != null) {
            RingLog.add("auto-start skipped: $blocked")
            return
        }
        RingLog.add("auto-starting tracking (${if (force) "permissions granted" else "tracking enabled"})")
        ContextCompat.startForegroundService(
            this, Intent(this, TrackingService::class.java)
        )
    }

    /** True when the OS will not Doze/kill us — i.e. battery optimization is ignored. */
    fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    /** Opens the system "Allow background run?" dialog (one-time; adds us to never-sleeping). */
    fun requestIgnoreBatteryOptimizations() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            // Some Samsung builds reject the dialog; fall back to manual settings screen.
            Log.w(TAG, "Ignore-battery-optimizations dialog failed, opening settings", e)
            openBatterySettingsManually()
        }
    }

    /** Best-effort jump to One UI battery settings where "Never sleeping apps" lives. */
    fun openBatterySettingsManually() {
        val samsungIntents = listOf(
            // One UI: Settings > Battery and device care > Battery > Background usage limits
            Intent().setClassName(
                "com.samsung.android.lool",
                "com.samsung.android.sm.ui.battery.BatteryActivity"
            ),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (intent in samsungIntents) {
            try {
                startActivity(intent)
                return
            } catch (_: Exception) {
            }
        }
    }

    @Composable
    private fun MainScreen() {
        val repository = remember { LocationRepository.get(this@MainActivity) }
        val prefs = remember { Prefs.get(this@MainActivity) }
        var tracking by remember { mutableStateOf(TrackingService.isRunning) }
        // Armed = the user tapped Start at least once and hasn't stopped since.
        // Drives auto-resume after reboot/update; shown separately from "running".
        var armed by remember { mutableStateOf(prefs.trackingEnabled) }
        var batteryOptimizedOut by remember { mutableStateOf(isIgnoringBatteryOptimizations()) }
        var selectedDate by remember { mutableStateOf(LocalDate.now()) }
        var dayPoints by remember { mutableStateOf<List<LocationPoint>>(emptyList()) }

        // Diagnostics state, refreshed alongside the presence poll below.
        var scanStatus by remember { mutableStateOf(TileScanner.scanStatusText()) }
        var recentAds by remember { mutableStateOf(TileScanner.recentEvents()) }
        var ignoredAds by remember { mutableStateOf(0) }
        var ignoredSdSamples by remember { mutableStateOf(emptyList<String>()) }
        var resumeTick by remember { mutableStateOf(0) }

        // Crash report from a previous run (written by CrashReporter), if any.
        var crashReport by remember { mutableStateOf(CrashReporter.readCrashLog(this@MainActivity)) }

        // Refresh state whenever the activity comes to the foreground (e.g. after
        // returning from the battery-settings screen).
        val lifecycleOwner = LocalLifecycleOwner.current
        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    // Revive the service if One UI killed it while we were away.
                    autoStartIfNeeded()
                    tracking = TrackingService.isRunning
                    armed = prefs.trackingEnabled
                    batteryOptimizedOut = isIgnoringBatteryOptimizations()
                    resumeTick++ // re-check BLE permission state after returning from settings
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }

        // Reload the track whenever the selected day changes; also refresh while
        // tracking so today's view stays live.
        LaunchedEffect(selectedDate, tracking) {
            val zone = ZoneId.systemDefault()
            val start = selectedDate.atStartOfDay(zone).toInstant().toEpochMilli()
            val end = selectedDate.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1
            dayPoints = repository.pointsBetween(start, end)
        }

        // Tile registration + live presence polling.
        val tileStore = remember { TileStore.get(this@MainActivity) }
        var tiles by remember { mutableStateOf(tileStore.tiles()) }
        var newTileName by remember { mutableStateOf("") }
        var newTileId by remember { mutableStateOf("") }
        var newTileKey by remember { mutableStateOf("") }
        var newTileUuid by remember { mutableStateOf("") }
        var newTileTdt by remember { mutableStateOf("") }
        var editingTile by remember { mutableStateOf<RegisteredTile?>(null) }
        var removingTile by remember { mutableStateOf<RegisteredTile?>(null) }
        var tileMenu by remember { mutableStateOf<RegisteredTile?>(null) }
        var showAddTile by remember { mutableStateOf(false) }
        var editName by remember { mutableStateOf("") }
        var editTdt by remember { mutableStateOf("") }
        var detections by remember { mutableStateOf<Map<String, Long>>(emptyMap()) }
        var ringStatus by remember { mutableStateOf<Map<String, String>>(emptyMap()) }

        LaunchedEffect(Unit) {
            while (true) {
                // Reconcile header/button state with reality: the service may have
                // died, or an optimistic tap may have been rejected by the OS.
                tracking = TrackingService.isRunning
                armed = prefs.trackingEnabled
                detections = TileScanService.snapshot()
                ringStatus = TileScanService.ringStatusSnapshot()
                scanStatus = TileScanner.scanStatusText()
                recentAds = TileScanner.recentEvents()
                ignoredAds = TileScanner.ignoredAdCount()
                ignoredSdSamples = TileScanner.ignoredServiceDataSamples()
                delay(3_000)
            }
        }

        // Whole page scrolls: with a fixed-height map + long diagnostics the content
        // used to overflow the screen with no way to reach the bottom.
        // safeDrawingPadding keeps content clear of the status bar (clock/battery) and
        // navigation bar — edge-to-edge otherwise puts the Start button under the icons.
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .verticalScroll(rememberScrollState())
        ) {
            // Header: title + tracking status + control
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("LocalTrack", style = MaterialTheme.typography.titleLarge)
                    // Three-state verdict, visible without digging through the log:
                    // running (green), armed but idle (amber — resumes on its own
                    // after reboot/update), or exactly why auto-start is not firing.
                    val blocked = remember(tracking, armed, resumeTick) { autoStartBlockReason() }
                    Text(
                        when {
                            tracking -> "Tracking is running"
                            blocked != null -> "Auto-start blocked: $blocked"
                            armed -> "Armed — will resume automatically"
                            else -> "Tracking is stopped"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = when {
                            tracking -> Color(0xFF2E7D32)
                            blocked != null -> Color(0xFFC62828)
                            armed -> Color(0xFFF9A825)
                            else -> MaterialTheme.colorScheme.onSurface
                        }
                    )
                }
                IconButton(onClick = { showAddTile = true }) {
                    Text("+", style = MaterialTheme.typography.headlineMedium)
                }
                Button(onClick = {
                    if (tracking || armed) {
                        // Deterministic stop: clear the armed flag FIRST, then kill
                        // both services directly. The old path routed through
                        // startForegroundService(ACTION_STOP), which depended on a
                        // TrackingService instance surviving onCreate — when promotion
                        // had failed after boot the service was a zombie, Stop did
                        // nothing, and TileScanService kept ringing the phone.
                        prefs.trackingEnabled = false
                        RingLog.add("ui: user stopped tracking")
                        stopService(Intent(this@MainActivity, TrackingService::class.java))
                        stopService(Intent(this@MainActivity, TileScanService::class.java))
                        tracking = false
                        armed = false
                    } else {
                        ContextCompat.startForegroundService(
                            this@MainActivity,
                            Intent(this@MainActivity, TrackingService::class.java)
                        )
                        tracking = true // optimistic; poll loop corrects within 3 s
                    }
                }) {
                    Text(if (tracking || armed) "Stop" else "Start")
                }
            }

            if (!batteryOptimizedOut) {
                OutlinedButton(
                    onClick = { requestIgnoreBatteryOptimizations() },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                ) {
                    Text("Allow background running (one-time)")
                }
                Text(
                    "Tracking may be paused when the screen is off. Tap the button above and " +
                        "choose Allow, or on Samsung: Settings → Battery → Background usage " +
                        "limits → add LocalTrack to “Never sleeping apps”.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
                OutlinedButton(
                    onClick = { openBatterySettingsManually() },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                ) {
                    Text("Open battery settings directly")
                }
            }

            // Date navigation
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = { selectedDate = selectedDate.minusDays(1) }) {
                    Text("◀")
                }
                Text(
                    selectedDate.format(DateTimeFormatter.ofPattern("EEE, MMM d, yyyy")),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
                if (selectedDate != LocalDate.now()) {
                    TextButton(onClick = { selectedDate = LocalDate.now() }) { Text("Today") }
                }
                TextButton(
                    onClick = { selectedDate = selectedDate.plusDays(1) },
                    enabled = selectedDate.isBefore(LocalDate.now())
                ) {
                    Text("▶")
                }
            }

            // Fixed height (not weight): weights don't work inside a scrollable column.
            // Card clips its contents to the rounded bounds, so the native MapView can
            // never draw over neighbouring UI (e.g. the Start button above).
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(280.dp)
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                TrackMap(points = dayPoints, modifier = Modifier.fillMaxSize())
            }

            // --- Tile trackers ---
            Text(
                "Tiles",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
            )
            if (tiles.isEmpty()) {
                Text(
                    "No tiles registered yet. Start tracking (scanning turns on with it), " +
                        "then paste a Tile's private ID below.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
            }
            tiles.forEach { tile ->
                val seen = detections[tile.privateId]
                val inRange = seen != null && System.currentTimeMillis() - seen < 90_000
                val ringMsg = ringStatus[tile.name]
                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            // Long-press opens the tile menu (Edit / Remove); no visible
                            // Edit or Remove buttons, so a stray tap can't touch either.
                            .combinedClickable(
                                onClick = {},
                                onLongClick = { tileMenu = tile }
                            ),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            if (inRange) "●" else "○",
                            color = if (inRange) Color(0xFF2E7D32) else Color.Gray,
                            modifier = Modifier.padding(end = 8.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(tile.name)
                            Text(
                                if (inRange) "In range" else "Away",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        if (!tile.authKey.isNullOrBlank()) {
                            Button(
                                enabled = inRange,
                                onClick = { TileScanService.ringTile(this@MainActivity, tile.privateId) }
                            ) {
                                Text("Ring")
                            }
                        }
                    }
                    if (ringMsg != null) {
                        Text(
                            ringMsg,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = Color.Gray,
                            modifier = Modifier.padding(start = 24.dp)
                        )
                    }
                }
            }

            // --- Diagnostics card: everything needed to debug detection, screenshot-friendly ---
            val perms = remember(resumeTick) {
                buildList {
                    fun check(p: String) = ContextCompat.checkSelfPermission(
                        this@MainActivity, p
                    ) == PackageManager.PERMISSION_GRANTED
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        add("SCAN " + if (check(Manifest.permission.BLUETOOTH_SCAN)) "✓" else "✗DENIED")
                        add("CONNECT " + if (check(Manifest.permission.BLUETOOTH_CONNECT)) "✓" else "✗DENIED")
                    }
                    add("LOCATION " + if (check(Manifest.permission.ACCESS_FINE_LOCATION)) "✓" else "✗DENIED")
                    // Background location is what makes boot-time FGS promotion eligible;
                    // shown separately because "while in use only" still passes the check above.
                    add("BG-LOC " + if (check(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) "✓" else "✗NOT GRANTED")
                }
            }
            val permsOk = perms.none { it.endsWith("DENIED") }
            val tableSizes = remember(tiles) { TileScanner.candidateSizes(this@MainActivity) }
            // Healthy = nothing for the user to fix right now. When healthy the whole
            // diagnostics area collapses to one gray line; any problem auto-expands it.
            // Long-press the header to force-expand/collapse manually (debug sessions).
            val diagHealthy = permsOk && notificationsAllowed() &&
                RingLog.lastPromoteFailure() == null &&
                ContextCompat.checkSelfPermission(
                    this@MainActivity, Manifest.permission.ACCESS_BACKGROUND_LOCATION
                ) == PackageManager.PERMISSION_GRANTED
            var diagExpanded by remember { mutableStateOf<Boolean?>(null) }
            val showDiag = diagExpanded ?: !diagHealthy
            var confirmDiagClear by remember { mutableStateOf(false) }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .combinedClickable(onClick = {}, onLongClick = { diagExpanded = !showDiag }),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Diagnostics  (build $BUILD_MARKER)  " + if (diagHealthy) "\u2713" else "\u26a0 needs attention",
                    style = MaterialTheme.typography.titleSmall,
                    color = if (diagHealthy) Color.Gray else Color(0xFFC62828),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }
            if (showDiag) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                ) {
                    Text("Scan: $scanStatus", style = MaterialTheme.typography.bodySmall)
                    // Last foreground-promotion failure, stored outside the ring buffer so
                    // it survives BLE chatter flushing. This is the root-cause evidence for
                    // "couldn't resume" nudges — visible without any log archaeology.
                    val lastFailure = remember(resumeTick) { RingLog.lastPromoteFailure() }
                    if (lastFailure != null) {
                        Text(
                            "Last resume failure: $lastFailure",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFC62828)
                        )
                    }
                    if (ignoredAds > 0) {
                        Text(
                            "$ignoredAds non-Tile advertisements received and ignored",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.Gray
                        )
                    }
                    if (ignoredSdSamples.isNotEmpty()) {
                        Text(
                            "Ignored ads that carried service data (ADtype:payload hex):",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.Gray
                        )
                        ignoredSdSamples.forEach {
                            Text(
                                it,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                    Text(
                        "Permissions: " + perms.joinToString("   "),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (permsOk) Color.Gray else Color(0xFFC62828)
                    )
                    if (!notificationsAllowed()) {
                        Text(
                            "⚠ Notifications denied — tracking still runs, but the ring alert and " +
                                "Stop action won't be visible. Grant notification permission in " +
                                "system settings.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFE65100)
                        )
                    }
                    // Boot-resume gate: without background location the OS refuses to
                    // promote the tracking service after a reboot (foreground-only
                    // permission + background caller = SecurityException). One tap fixes it.
                    val bgLocGranted = remember(resumeTick) {
                        ContextCompat.checkSelfPermission(
                            this@MainActivity, Manifest.permission.ACCESS_BACKGROUND_LOCATION
                        ) == PackageManager.PERMISSION_GRANTED
                    }
                    if (!bgLocGranted) {
                        Text(
                            "⚠ Location is \"while in use\" only — tracking cannot resume by itself " +
                                "after a reboot. Tap below and choose \"Allow all the time\".",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFE65100)
                        )
                        OutlinedButton(onClick = { requestBackgroundLocation() }) {
                            Text("Allow location all the time")
                        }
                    }
                    if (!permsOk) {
                        OutlinedButton(onClick = {
                            val needed = buildList {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                    add(Manifest.permission.BLUETOOTH_SCAN)
                                    add(Manifest.permission.BLUETOOTH_CONNECT)
                                }
                                add(Manifest.permission.ACCESS_FINE_LOCATION)
                            }.filter {
                                ContextCompat.checkSelfPermission(this@MainActivity, it) !=
                                    PackageManager.PERMISSION_GRANTED
                            }
                            if (needed.isNotEmpty()) permissionLauncher.launch(needed.toTypedArray())
                        }) {
                            Text("Re-request Bluetooth permissions")
                        }
                    }
                    tiles.forEach { tile ->
                        val size = tableSizes[tile.name]
                        Text(
                            buildString {
                                append("${tile.name}: key ${mask(tile.authKey)}  uuid ${mask(tile.tileUuid)}")
                                append(if (tile.expectedTdt.isNullOrBlank()) "  tdt ✗" else "  tdt ✓")
                                append(if (size != null && size > 0) "  table=$size" else "  NO TABLE (key/uuid missing or invalid)")
                            },
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    if (recentAds.isEmpty()) {
                        Text(
                            "No BLE advertisements received yet. Hold a tile right next to the phone " +
                                "and watch this list. Note: if nRF Connect is CONNECTED to a tile, " +
                                "that tile stops advertising — disconnect it first.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    } else {
                        Text("Recent advertisements:", style = MaterialTheme.typography.bodySmall)
                        recentAds.forEach {
                            Text(
                                it,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }

                // --- Ring log: raw BLE/GATT events for diagnosing tile-button → phone ring ---
                val ringLines by RingLog.lines.collectAsState()
                if (ringLines.isNotEmpty()) {
                    Text(
                        "Ring log:",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.Gray,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                    ) {
                        ringLines.forEach {
                            Text(
                                it,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }

                // --- Event log: persisted high-value events only (boot chain, promote
                // failures/recoveries) — immune to BLE-chatter eviction, own prefs key ---
                val eventLines by RingLog.events.collectAsState()
                if (eventLines.isNotEmpty()) {
                    Text(
                        "Event log:",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.Gray,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                    ) {
                        eventLines.forEach {
                            Text(
                                it,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }

                // Wipe past evidence once a problem is diagnosed or a bug report is done.
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = { confirmDiagClear = true }) {
                        Text("Clear", style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (confirmDiagClear) {
                    AlertDialog(
                        onDismissRequest = { confirmDiagClear = false },
                        title = { Text("Clear diagnostics?") },
                        text = {
                            Text(
                                "Deletes the ring log, event log and stored promote failure. " +
                                    "Scanning, permissions and tiles are unaffected."
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                RingLog.clear()
                                TileScanner.clearDiagnostics()
                                recentAds = TileScanner.recentEvents()
                                ignoredAds = 0
                                ignoredSdSamples = emptyList()
                                confirmDiagClear = false
                            }) { Text("Clear") }
                        },
                        dismissButton = {
                            TextButton(onClick = { confirmDiagClear = false }) { Text("Cancel") }
                        }
                    )
                }

            }

            Text(
                "${dayPoints.size} points on this day",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
            )
        }

        // Add-tile window — opened from the "+" in the top bar. Kept off the main
        // screen because it's a rare, form-heavy flow that would otherwise clutter
        // the list; all validation/dedup logic lives in tileStore.add().
        if (showAddTile) {
            Dialog(onDismissRequest = { showAddTile = false }) {
                Surface(
                    shape = MaterialTheme.shapes.extraLarge,
                    tonalElevation = 6.dp,
                    modifier = Modifier.fillMaxWidth(0.92f)
                ) {
                    Column(
                        modifier = Modifier
                            .padding(24.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        Text("Add tile", style = MaterialTheme.typography.headlineSmall)
                        OutlinedTextField(
                            value = newTileName,
                            onValueChange = { newTileName = it },
                            label = { Text("Name") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().padding(top = 16.dp)
                        )
                        OutlinedTextField(
                            value = newTileId,
                            onValueChange = { newTileId = it },
                            label = { Text("Private ID") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                        )
                        OutlinedTextField(
                            value = newTileKey,
                            onValueChange = { newTileKey = it },
                            label = { Text("Auth key (optional — enables ringing)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                        )
                        OutlinedTextField(
                            value = newTileUuid,
                            onValueChange = { newTileUuid = it },
                            label = { Text("Tile UUID (from cloud fetch)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                        )
                        OutlinedTextField(
                            value = newTileTdt,
                            onValueChange = { newTileTdt = it },
                            label = { Text("Expected TDT (optional — enables tile-button ringing)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                        )
                        Text(
                            "The auth key + Tile UUID unlock two-way ringing and presence " +
                                "detection for modern tiles: their advertised ID rotates through " +
                                "8641 values derived from these secrets, which the app computes " +
                                "itself. Without them only old-style (static-ID) tiles show presence.",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 12.dp)
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                        ) {
                            TextButton(onClick = {
                                newTileName = ""
                                newTileId = ""
                                newTileKey = ""
                                newTileUuid = ""
                                newTileTdt = ""
                                showAddTile = false
                            }) {
                                Text("Cancel")
                            }
                            Button(onClick = {
                                if (tileStore.add(newTileName, newTileId, newTileKey, newTileTdt, newTileUuid)) {
                                    tiles = tileStore.tiles()
                                    newTileName = ""
                                    newTileId = ""
                                    newTileKey = ""
                                    newTileUuid = ""
                                    newTileTdt = ""
                                    showAddTile = false
                                }
                            }) {
                                Text("Add")
                            }
                        }
                    }
                }
            }
        }

        // Edit a registered tile: rename it and/or set its expected TDT config
        // (needed for tile-button-press → phone-ring). Blank fields keep old values.
        editingTile?.let { tile ->
            AlertDialog(
                onDismissRequest = { editingTile = null },
                title = { Text("Edit ${tile.name}") },
                text = {
                    Column {
                        OutlinedTextField(
                            value = editName,
                            onValueChange = { editName = it },
                            label = { Text("Name") },
                            singleLine = true
                        )
                        OutlinedTextField(
                            value = editTdt,
                            onValueChange = { editTdt = it },
                            label = { Text("Expected TDT (from get_tile_keys.py)") },
                            singleLine = true,
                            modifier = Modifier.padding(top = 8.dp)
                        )
                    }
                },
                confirmButton = {
                    Button(onClick = {
                        tileStore.update(tile.privateId, editName, editTdt)
                        tiles = tileStore.tiles()
                        editingTile = null
                    }) {
                        Text("Save")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { editingTile = null }) {
                        Text("Cancel")
                    }
                }
            )
        }

        // Tile menu — reachable only via long-press on the tile row.
        tileMenu?.let { tile ->
            AlertDialog(
                onDismissRequest = { tileMenu = null },
                title = { Text(tile.name) },
                text = { Text("What do you want to do with this tile?") },
                confirmButton = {
                    Button(onClick = {
                        editingTile = tile
                        editName = tile.name
                        editTdt = tile.expectedTdt ?: ""
                        tileMenu = null
                    }) {
                        Text("Edit")
                    }
                },
                dismissButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = {
                            removingTile = tile
                            tileMenu = null
                        }) {
                            Text("Remove")
                        }
                        TextButton(onClick = { tileMenu = null }) {
                            Text("Cancel")
                        }
                    }
                }
            )
        }

        // Remove a registered tile — only reachable via long-press on the tile row,
        // and always behind this confirmation so it can't happen by accident.
        removingTile?.let { tile ->
            AlertDialog(
                onDismissRequest = { removingTile = null },
                title = { Text("Remove ${tile.name}?") },
                text = { Text("The tile stops being scanned for presses and rings. This cannot be undone.") },
                confirmButton = {
                    Button(onClick = {
                        tileStore.remove(tile.privateId)
                        tiles = tileStore.tiles()
                        removingTile = null
                    }) {
                        Text("Remove")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { removingTile = null }) {
                        Text("Cancel")
                    }
                }
            )
        }

        // Shown after a crash: full stack trace so it can be screenshotted without adb.
        crashReport?.let { report ->
            val clipboard = LocalClipboardManager.current
            AlertDialog(
                onDismissRequest = { },
                title = { Text("Last crash") },
                text = {
                    Column(modifier = Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                        Text(
                            report,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = { clipboard.setText(AnnotatedString(report)) }) {
                        Text("Copy")
                    }
                },
                dismissButton = {
                    TextButton(onClick = {
                        CrashReporter.clear(this@MainActivity)
                        crashReport = null
                    }) {
                        Text("Clear")
                    }
                }
            )
        }
    }

    /** Masked preview of a secret: enough to spot paste typos in a screenshot, not enough to leak it. */
    private fun mask(s: String?): String = when {
        s.isNullOrBlank() -> "—"
        s.length <= 8 -> "••••"
        else -> s.take(4) + "…" + s.takeLast(4)
    }

    companion object {
        private const val TAG = "MainActivity"
    }
}