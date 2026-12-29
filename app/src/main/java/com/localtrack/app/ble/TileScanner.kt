package com.localtrack.app.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanRecord
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.util.Log
import com.localtrack.app.data.RegisteredTile
import com.localtrack.app.data.TileStore

/**
 * BLE scan filtered to Tile's advertisement service UUIDs (0xFEED / 0xFEEC).
 *
 * Matching: modern tiles (privateIdVersion 2) rotate their advertised identity through
 * 8641 HMAC-derived values, so we precompute the whole candidate table per registered
 * tile from its authKey + tileUuid ([TilePrivateIds]) and match the FEED service data
 * bytes against it. Old-style tiles (version 0) advertise their static ID directly;
 * those keep the legacy hex-substring match on any payload blob.
 */
class TileScanner(
    private val context: Context,
    private val onTileSeen: (privateId: String, mac: String, rssi: Int) -> Unit
) {

    private val manager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager

    /** Cached candidate tables, keyed by tile identity; rebuilt when the store changes. */
    private var candidates: Map<RegisteredTile, Map<String, Int>>? = null
    private var cachedTiles: List<RegisteredTile> = emptyList()

    /**
     * Epoch ms of the last scan result from ANY advertiser (matched or not), stamped
     * at start(). The service's watchdog uses this to tell "scan silently died" apart
     * from "no Tile tags around": a live BLE environment always delivers some results.
     */
    @Volatile
    var lastResultAt: Long = 0L
        private set

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            lastResultAt = System.currentTimeMillis()
            handle(result)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            if (results.isNotEmpty()) lastResultAt = System.currentTimeMillis()
            results.forEach { handle(it) }
        }

        override fun onScanFailed(errorCode: Int) {
            Log.w(TAG, "BLE scan failed with error $errorCode")
            noteScanStatus("FAILED — onScanFailed code=$errorCode" + hintFor(errorCode))
        }
    }

    @SuppressLint("MissingPermission") // caller checks BLUETOOTH_SCAN / CONNECT
    fun start() {
        val scanner = manager.adapter?.bluetoothLeScanner ?: run {
            Log.w(TAG, "No BLE scanner available (Bluetooth off?)")
            noteScanStatus("no BLE scanner (Bluetooth off?)")
            return
        }
        runCatching {
            // No hardware ScanFilters on purpose: some BLE stacks match the UUID in
            // hardware but deliver results with a stripped (null) scan record, so we
            // never see the service-data bytes. Unfiltered scan + software filter below.
            // 12-29x: BALANCED instead of LOW_LATENCY — cuts the BLE radio duty cycle
            // hard (real battery win) at the cost of a few seconds' lag on presence
            // changes; Tile advertises every ~2 s so detection stays comfortable.
            scanner.startScan(
                emptyList(),
                ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
                    .build(),
                callback
            )
            lastResultAt = System.currentTimeMillis()
            noteScanStatus("started — unfiltered BALANCED scan, FEED/FEEC filtered in software")
        }.onFailure {
            Log.w(TAG, "startScan failed", it)
            noteScanStatus("startScan threw: ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        val scanner = manager.adapter?.bluetoothLeScanner ?: return
        runCatching { scanner.stopScan(callback) }
        noteScanStatus("stopped")
    }

    private fun handle(result: ScanResult) {
        val record = result.scanRecord ?: return
        // Software filter: parse the raw AD structures ourselves instead of comparing
        // ScanRecord.getServiceData()'s ParcelUuid keys — on some OEM BLE stacks those
        // keys never compare equal to the expanded 128-bit FEED/FEEC constants, so Tile
        // ads were silently dropped. advertisingDataMap (AD type -> raw bytes) plus a
        // manual walk of getBytes() as fallback are immune to that quirk.
        val parsed = parseServiceData(record)
        if (parsed.tilePayloads.isEmpty()) {
            ignoredAds++
            if (parsed.allPayloadHex.isNotEmpty()) {
                noteIgnoredServiceData(
                    "${result.device.address} rssi=${result.rssi} " + parsed.allPayloadHex.joinToString(" ")
                )
            }
            return
        }
        // Diagnostics: remember every Tile advertisement the OS delivers, matched or not.
        noteAdvert(
            "${result.device.address} rssi=${result.rssi} " +
                parsed.tilePayloads.joinToString(" ") { it.toHex() }
        )
        val tiles = TileStore.get(context).tiles()
        if (tiles.isEmpty()) return

        // Rebuild the v2 candidate tables only when the registered list changed.
        if (candidates == null || tiles != cachedTiles) {
            cachedTiles = tiles
            candidates = buildCandidates(tiles)
        }
        val table = candidates!!

        // --- v2 rotating IDs: match raw FEED service data bytes against the table ---
        for (bytes in parsed.tilePayloads) {
            val pid = TilePrivateIds.extract(bytes)?.toHex() ?: continue
            for (tile in tiles) {
                val ctr = table.getValue(tile)[pid]
                if (ctr != null) {
                    Log.d(TAG, "v2 match: ${tile.name} (ctr=$ctr)")
                    noteMatch(tile.name)
                    report(tile, result)
                    return
                }
            }
        }

        // --- legacy v0 tiles: static ID appears as hex inside some payload blob ---
        val legacyTiles = tiles.filter { it.tileUuid.isNullOrBlank() }
        if (legacyTiles.isEmpty()) return
        val blobs = mutableListOf<String>()
        blobs.addAll(parsed.allPayloadHex)
        record.manufacturerSpecificData?.let { msd ->
            for (i in 0 until msd.size()) blobs.add(msd.valueAt(i).toHex())
        }
        for (blob in blobs) {
            for (tile in legacyTiles) {
                if (blob.contains(tile.privateId, ignoreCase = true)) {
                    noteMatch("${tile.name} (legacy)")
                    report(tile, result)
                    return
                }
            }
        }
    }

    /** Result of scanning one advertisement's AD structures for service data. */
    private class ServiceDataParse(
        /** Payloads (UUID bytes stripped) of FEED/FEEC entries — the Tile candidates. */
        val tilePayloads: List<ByteArray>,
        /** Hex of every service-data payload, any UUID — used by the legacy matcher. */
        val allPayloadHex: List<String>
    )

    /**
     * Extracts service data from [record] via its raw AD structures.
     *
     * Primary source: [ScanRecord.getAdvertisingDataMap] (AD type -> bytes, no UUID
     * objects involved). If that map is missing/empty we walk the raw [ScanRecord.getBytes]
     * ourselves. Service-data AD types: 0x16 = 16-bit UUID, 0x20 = 32-bit, 0x21 = 128-bit;
     * the UUID is stored little-endian ahead of the payload.
     */
    private fun parseServiceData(record: ScanRecord): ServiceDataParse {
        val tilePayloads = ArrayList<ByteArray>()
        val allPayloadHex = ArrayList<String>()
        val adMap = record.advertisingDataMap
        if (adMap != null && !adMap.isEmpty()) {
            for ((adType, data) in adMap) {
                consumeServiceData(adType, data, tilePayloads, allPayloadHex)
            }
        } else {
            // Fallback: manual AD-structure walk over the raw scan-record bytes.
            val raw = record.bytes ?: return ServiceDataParse(tilePayloads, allPayloadHex)
            var i = 0
            while (i < raw.size) {
                val len = raw[i].toInt() and 0xFF
                if (len == 0 || i + 1 + len > raw.size) break
                consumeServiceData(raw[i + 1].toInt() and 0xFF, raw.copyOfRange(i + 2, i + 1 + len), tilePayloads, allPayloadHex)
                i += 1 + len
            }
        }
        return ServiceDataParse(tilePayloads, allPayloadHex)
    }

    /** Handles one AD element: keeps FEED/FEEC payloads, records hex of any service data. */
    private fun consumeServiceData(
        adType: Int,
        data: ByteArray?,
        tilePayloads: MutableList<ByteArray>,
        allPayloadHex: MutableList<String>
    ) {
        if (data == null) return
        val uuidLen = when (adType) {
            AD_SERVICE_DATA_16BIT -> 2
            AD_SERVICE_DATA_32BIT -> 4
            AD_SERVICE_DATA_128BIT -> 16
            else -> return
        }
        if (data.size <= uuidLen) return
        val payload = data.copyOfRange(uuidLen, data.size)
        allPayloadHex.add("%02X".format(adType) + ":" + payload.toHex())
        val isTile = when (uuidLen) {
            2 -> data.startsWith(FEED16) || data.startsWith(FEEC16)
            4 -> data.startsWith(FEED32) || data.startsWith(FEEC32)
            else -> data.startsWith(FEED128) || data.startsWith(FEEC128)
        }
        if (isTile) tilePayloads.add(payload)
    }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean {
        if (size < prefix.size) return false
        for (i in prefix.indices) if (this[i] != prefix[i]) return false
        return true
    }

    private fun report(tile: RegisteredTile, result: ScanResult) {
        @SuppressLint("MissingPermission") // BLUETOOTH_CONNECT granted by caller flow
        onTileSeen(tile.privateId, result.device.address, result.rssi)
    }

    /** Builds the 8641-entry candidate table for every tile that has authKey + tileUuid. */
    private fun buildCandidates(tiles: List<RegisteredTile>): Map<RegisteredTile, Map<String, Int>> {
        val out = HashMap<RegisteredTile, Map<String, Int>>()
        for (tile in tiles) {
            val key = tile.authKey?.let { TilePrivateIds.decodeSecret(it) }
            val uuid = tile.tileUuid?.let { TilePrivateIds.decodeTileUuid(it) }
            if (key != null && uuid != null) {
                out[tile] = TilePrivateIds.candidates(key, uuid)
            } else {
                out[tile] = emptyMap() // legacy path handles this tile
            }
        }
        return out
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02X".format(it) }

    companion object {
        private const val TAG = "TileScanner"

        // Service-data AD types (BT spec): 0x16 = 16-bit UUID, 0x20 = 32-bit, 0x21 = 128-bit.
        private const val AD_SERVICE_DATA_16BIT = 0x16
        private const val AD_SERVICE_DATA_32BIT = 0x20
        private const val AD_SERVICE_DATA_128BIT = 0x21

        // Tile's service UUIDs in the little-endian wire form used inside AD structures:
        // 0xFEED / 0xFEEC, plus their base-UUID expansions for the 32/128-bit AD types.
        private val FEED16 = byteArrayOf(0xED.toByte(), 0xFE.toByte())
        private val FEEC16 = byteArrayOf(0xEC.toByte(), 0xFE.toByte())
        private val FEED32 = byteArrayOf(0xED.toByte(), 0xFE.toByte(), 0, 0)
        private val FEEC32 = byteArrayOf(0xEC.toByte(), 0xFE.toByte(), 0, 0)
        private val FEED128 = byteArrayOf(
            0xED.toByte(), 0xFE.toByte(), 0, 0, 0, 0, 0x10, 0,
            0x80.toByte(), 0, 0, 0x80.toByte(), 0x5F.toByte(), 0x9B.toByte(), 0x34.toByte(), 0xFB.toByte()
        )
        private val FEEC128 = byteArrayOf(
            0xEC.toByte(), 0xFE.toByte(), 0, 0, 0, 0, 0x10, 0,
            0x80.toByte(), 0, 0, 0x80.toByte(), 0x5F.toByte(), 0x9B.toByte(), 0x34.toByte(), 0xFB.toByte()
        )

        /** Count of non-Tile advertisements skipped by the software filter (diagnostics). */
        @Volatile private var ignoredAds = 0
        fun ignoredAdCount(): Int = ignoredAds

        // ---- Diagnostics (read by the main screen so issues are screenshot-able) ----

        @Volatile private var scanStatus = "not started yet"
        @Volatile private var scanStatusAt = 0L

        private val eventsLock = Any()
        private val recentEvents = ArrayDeque<String>()
        private const val MAX_EVENTS = 12
        private val timeFormat = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)

        fun noteScanStatus(status: String) {
            scanStatus = status
            scanStatusAt = System.currentTimeMillis()
        }

        fun scanStatusText(): String =
            if (scanStatusAt > 0) "$scanStatus @ ${timeFormat.format(java.util.Date(scanStatusAt))}"
            else scanStatus

        private fun noteAdvert(line: String) {
            synchronized(eventsLock) {
                recentEvents.addFirst("[${timeFormat.format(java.util.Date())}] $line")
                while (recentEvents.size > MAX_EVENTS) recentEvents.removeLast()
            }
        }

        // Samples of ignored ads that DID carry service data (any UUID) — proves whether
        // Tile ads are arriving at all when no FEED/FEEC match happens.
        private val ignoredSdSamples = ArrayDeque<String>()
        private const val MAX_SD_SAMPLES = 5

        private fun noteIgnoredServiceData(line: String) {
            synchronized(eventsLock) {
                if (ignoredSdSamples.any { it.substringAfter("] ") == line }) return
                ignoredSdSamples.addFirst("[${timeFormat.format(java.util.Date())}] $line")
                while (ignoredSdSamples.size > MAX_SD_SAMPLES) ignoredSdSamples.removeLast()
            }
        }

        fun ignoredServiceDataSamples(): List<String> =
            synchronized(eventsLock) { ignoredSdSamples.toList() }

        private fun noteMatch(name: String) {
            synchronized(eventsLock) {
                if (recentEvents.isNotEmpty()) recentEvents[0] += "  → MATCH $name"
            }
        }

        /** Newest-first list of raw advertisements seen by the scan callback. */
        fun recentEvents(): List<String> = synchronized(eventsLock) { recentEvents.toList() }

        /** Resets the in-memory diagnostics counters/samples (does not touch scanning). */
        fun clearDiagnostics() {
            ignoredAds = 0
            synchronized(eventsLock) {
                recentEvents.clear()
                ignoredSdSamples.clear()
            }
        }

        /** Candidate-table size per tile name; -1 means key/uuid missing or undecodable. */
        fun candidateSizes(context: Context): Map<String, Int> {
            val out = LinkedHashMap<String, Int>()
            for (tile in TileStore.get(context).tiles()) {
                val key = tile.authKey?.let { TilePrivateIds.decodeSecret(it) }
                val uuid = tile.tileUuid?.let { TilePrivateIds.decodeTileUuid(it) }
                out[tile.name] =
                    if (key != null && uuid != null) TilePrivateIds.candidates(key, uuid).size
                    else -1
            }
            return out
        }

        fun hintFor(errorCode: Int): String = when (errorCode) {
            ScanCallback.SCAN_FAILED_INTERNAL_ERROR -> " (internal error)"
            ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED -> " (device has no BLE)"
            3 -> " (BLE scan resources exhausted — close other scanner apps)"
            4 -> " (Android refused to start — app considered backgrounded?)"
            5 -> " (scan already running — harmless)"
            else -> ""
        }
    }
}