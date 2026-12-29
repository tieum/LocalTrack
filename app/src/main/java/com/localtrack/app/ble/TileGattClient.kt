package com.localtrack.app.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.localtrack.app.RingLog
import com.localtrack.app.ble.ToaProtocol.FrameKind
import java.security.SecureRandom
import java.util.UUID

/**
 * Android port of jose1711's ring_ble.py TileRinger: connects to a Tile over GATT,
 * runs the TOA/MEP handshake (TDI -> randA -> open channel -> READY -> TFC/TDG ->
 * TCU -> finish), then keeps the authenticated session alive so TDT button-press
 * events can be received and ring commands sent.
 *
 * Everything runs on a dedicated [HandlerThread]; GATT binder callbacks are reposted
 * there, and no step ever blocks waiting for a reply — pending replies are matched by
 * TOA prefix with postDelayed timeouts (a generation counter invalidates stale ones).
 */
class TileGattClient(
    private val context: Context,
    private val device: BluetoothDevice,
    private val authKey: ByteArray,
    private val expectedTdt: ByteArray?,
    private val onEvent: (Event) -> Unit
) {

    sealed interface Event {
        /** Handshake finished; the session is live (TDT events + ring possible). */
        data object Authenticated : Event

        /** Tile button pressed. [double] = double-tap rather than single tap. */
        data class TdtClick(val double: Boolean) : Event

        /** GATT disconnected (also emitted once after [stop]). */
        data object Disconnected : Event

        /** Unrecoverable error during connect/handshake; the client is dead. */
        data class Failed(val message: String) : Event
    }

    private enum class Phase { IDLE, CONNECTING, DISCOVERING, SUBSCRIBING, HANDSHAKING, LIVE, DEAD }

    private val thread = HandlerThread("TileGatt-${device.address}").apply { start() }
    private val handler = Handler(thread.looper)
    private val mainHandler = Handler(context.mainLooper)

    @Volatile private var phase: Phase = Phase.IDLE
    private var gatt: BluetoothGatt? = null

    // --- session state (handler-thread only) ---
    private val localToken = ByteArray(4).also { SecureRandom().nextBytes(it) }
    private var randA = ByteArray(0)
    private var channelPrefix: Byte? = null
    private var channelData = ByteArray(0)
    private var authKeyHmac: ByteArray? = null
    private var nonceA = 0L
    private var features: ByteArray? = null
    private var tileIdHex: String? = null

    // pending reply matching: TOA prefix -> callback; timeout Runnables cancel on reply/teardown
    private val pending = mutableMapOf<Int, (ByteArray?) -> Unit>()
    private val pendingTimeouts = mutableMapOf<Int, Runnable>()
    private var generation = 0
    private var tdgDone = false
    private var tfcSent = false

    private var mepCommandChar: BluetoothGattCharacteristic? = null
    private var mepResponseChar: BluetoothGattCharacteristic? = null

    // Write serialization (handler-thread only): Android can drop or corrupt consecutive
    // writeCharacteristic() calls made before the previous onCharacteristicWrite completes
    // (node-tile awaits every write via noble). Frames are queued and sent one at a time.
    private val writeQueue = ArrayDeque<ByteArray>()
    private var writeInFlight = false
    private var writeInFlightLen = 0

    // --- public API (callable from any thread) --------------------------------------

    fun start() = post { if (phase == Phase.IDLE) connect() }

    /** Send a ring command. Only valid once [Event.Authenticated] was emitted. */
    fun ring(seconds: Int = 5) = post {
        if (phase != Phase.LIVE) {
            Log.w(TAG, "ring() ignored, phase=$phase")
            return@post
        }
        var payload = ToaProtocol.VOLUME_MED
        if (ToaProtocol.featureSupported(features, "TSD")) payload += byteArrayOf(seconds.toByte())
        sendCid(5, byteArrayOf(2) + payload, waitPrefix = 7, timeoutMs = 10_000) { }
    }

    fun stop() = post { teardown("stopped") }

    private fun post(block: () -> Unit) {
        if (thread.isAlive) handler.post(block) else block()
    }

    // --- GATT plumbing -----------------------------------------------------------------

    @SuppressLint("MissingPermission") // caller guarantees BLUETOOTH_CONNECT
    private fun connect() {
        phase = Phase.CONNECTING
        RingLog.add("connect to ${device.address}")
        val g = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        if (g == null) {
            fail("connectGatt returned null")
        } else {
            gatt = g
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            val connected = newState == BluetoothProfile.STATE_CONNECTED &&
                status == BluetoothGatt.GATT_SUCCESS
            post {
                if (phase == Phase.DEAD) { g.close(); return@post }
                if (connected) {
                    phase = Phase.DISCOVERING
                    g.discoverServices()
                } else {
                    val unexpected = phase != Phase.IDLE
                    teardown("gatt ${if (status == 0) "disconnected" else "status=$status"}")
                    if (unexpected) emitEvent(Event.Disconnected)
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            post {
                if (phase != Phase.DISCOVERING) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) { fail("discoverServices status=$status"); return@post }
                val service = g.getService(ToaProtocol.FEED_SERVICE)
                val cmd = service?.getCharacteristic(ToaProtocol.MEP_COMMAND_CHAR)
                val resp = service?.getCharacteristic(ToaProtocol.MEP_RESPONSE_CHAR)
                if (service == null || cmd == null || resp == null) {
                    fail("FEED service / MEP characteristics not found")
                    return@post
                }
                mepCommandChar = cmd
                mepResponseChar = resp
                phase = Phase.SUBSCRIBING
                @Suppress("DEPRECATION")
                g.setCharacteristicNotification(resp, true)
                val cccd = resp.getDescriptor(CCCD_UUID)
                if (cccd == null) { fail("no CCCD on MEP response char"); return@post }
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                if (!g.writeDescriptor(cccd)) fail("writeDescriptor(CCCD) call failed")
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            post {
                if (phase != Phase.SUBSCRIBING) return@post
                if (descriptor.uuid != CCCD_UUID) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    fail("enabling notifications failed (status=$status)")
                    return@post
                }
                phase = Phase.HANDSHAKING
                startHandshake()
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            post {
                RingLog.add("write status=$status len=$writeInFlightLen")
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    Log.w(TAG, "onCharacteristicWrite status=$status")
                }
                writeInFlight = false
                if (phase == Phase.DEAD) return@post
                val next = writeQueue.removeFirstOrNull()
                if (next != null) {
                    val g2 = gatt
                    if (g2 != null) sendNow(g2, next) else writeQueue.clear()
                }
            }
        }

        @Deprecated("use the byte[] overload")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            onNotification(c.value)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            onNotification(value)
        }

        private fun onNotification(value: ByteArray) {
            post { handleNotification(value) }
        }
    }

    // --- MEP frame handling --------------------------------------------------------------

    private fun handleNotification(raw: ByteArray) {
        val rawHex = ToaProtocol.bytesToHex(raw)
        RingLog.add("notify raw($rawHex.length B): $rawHex")
        if (phase == Phase.DEAD || phase == Phase.IDLE) {
            RingLog.add("  dropped: phase=$phase")
            return
        }
        val frame = ToaProtocol.parseMepResponse(raw, localToken, channelPrefix)
        if (frame.kind == FrameKind.INVALID || frame.toaPrefix == null) {
            RingLog.add("  dropped: INVALID kind=${frame.kind} prefix=${frame.toaPrefix}")
            return
        }
        val clean = ToaProtocol.cleanToaBytes(frame.kind == FrameKind.CONNECTIONLESS, frame.data)
        RingLog.add("  parsed: prefix=${frame.toaPrefix} (${ToaProtocol.TOA_RSP[frame.toaPrefix] ?: "?"}) kind=${frame.kind} data=${ToaProtocol.bytesToHex(clean)}")
        Log.d(TAG, "rx prefix=${frame.toaPrefix} kind=${frame.kind} data=${ToaProtocol.bytesToHex(clean)}")

        val reply = pending.remove(frame.toaPrefix!!)
        if (reply != null) {
            RingLog.add("  -> matched pending reply for prefix ${frame.toaPrefix}")
            reply(clean)
            return
        }
        handleUnsolicited(frame.toaPrefix!!, clean)
    }

    private fun handleUnsolicited(prefix: Int, data: ByteArray) {
        when (ToaProtocol.TOA_RSP[prefix]) {
            "TDG" -> if (data.isNotEmpty() && data[0] == 1.toByte() && !tdgDone) {
                // final diagnostics chunk -> handshake complete (ring_ble path);
                // for TFC tiles this may never arrive, hence the lenient timeout below.
                tdgDone = true
                afterTdg()
            }
            "TKA" -> if (data.isNotEmpty() && data[0] == 3.toByte()) {
                sendCid(8, byteArrayOf(3)) { } // heartbeat ack
            }
            "TDT" -> if (phase == Phase.LIVE) {
                // after cleanToa the layout is [subPrefix, ...]: sub-prefix 1 = subscribe ACK
                // (config echo follows), sub-prefix 2 = click event with clickType
                // 0x00 = single tap, 0x02 = double tap.
                val click = when {
                    data.size >= 2 && data[0] == 1.toByte() -> {
                        RingLog.add("TDT subscribed ✓ (ack: ${ToaProtocol.bytesToHex(data)})")
                        null
                    }
                    data.size >= 2 && data[0] == 2.toByte() && data[1] == 0.toByte() -> false
                    data.size >= 2 && data[0] == 2.toByte() && data[1] == 2.toByte() -> true
                    else -> null
                }
                if (click != null) {
                    RingLog.add("TDT CLICK ${if (click) "DOUBLE" else "SINGLE"}!")
                    emitEvent(Event.TdtClick(click))
                } else {
                    RingLog.add("  TDT frame but payload unmatched: ${ToaProtocol.bytesToHex(data)}")
                }
            } else {
                RingLog.add("  TDT frame ignored: phase=$phase (not LIVE)")
            }
            "TRM" -> Unit // RSSI monitoring notifications — not needed
            else -> {
                RingLog.add("  unhandled prefix=$prefix (${ToaProtocol.TOA_RSP[prefix] ?: "?"})")
                Log.d(TAG, "unhandled notification prefix=$prefix")
            }
        }
    }

    // --- send helpers --------------------------------------------------------------------

    private fun writeMep(frame: ByteArray): Boolean {
        val g = gatt ?: return false
        if (writeInFlight) {
            writeQueue.addLast(frame)
            return true
        }
        return sendNow(g, frame)
    }

    /** Hands one frame to the stack; only called when no write is in flight. */
    private fun sendNow(g: BluetoothGatt, frame: ByteArray): Boolean {
        val c = mepCommandChar ?: return false
        @Suppress("DEPRECATION")
        c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        c.value = frame
        val ok = g.writeCharacteristic(c)
        writeInFlight = ok
        writeInFlightLen = frame.size
        if (!ok) RingLog.add("write rejected by stack (len=${frame.size})")
        return ok
    }

    /** Registers the pending reply + timeout BEFORE writing, so a fast reply can't be missed. */
    private fun sendAndWait(
        frame: ByteArray,
        waitPrefix: Int?,
        timeoutMs: Long,
        onReply: (ByteArray?) -> Unit
    ) {
        val gen = generation
        if (waitPrefix != null) {
            val timeoutRunnable = object : Runnable {
                override fun run() {
                    if (gen != generation) return
                    if (pending.remove(waitPrefix) != null) {
                        Log.w(TAG, "timeout waiting for prefix $waitPrefix")
                        onReply(null)
                    }
                }
            }
            pendingTimeouts[waitPrefix] = timeoutRunnable
            pending[waitPrefix] = { resp ->
                handler.removeCallbacks(timeoutRunnable)
                pendingTimeouts.remove(waitPrefix)
                if (gen == generation) onReply(resp)
            }
            handler.postDelayed(timeoutRunnable, timeoutMs)
        }
        if (!writeMep(frame)) {
            if (waitPrefix != null) {
                pending.remove(waitPrefix)
                pendingTimeouts[waitPrefix]?.let { handler.removeCallbacks(it) }
                pendingTimeouts.remove(waitPrefix)
            }
            fail("write failed")
        }
    }

    private fun sendPreAuth(prefix: Int, data: ByteArray, waitPrefix: Int? = null, timeoutMs: Long = 10_000, onReply: (ByteArray?) -> Unit) {
        sendAndWait(ToaProtocol.buildPreAuthFrame(prefix, data, localToken), waitPrefix, timeoutMs, onReply)
    }

    private fun sendCid(prefix: Int, data: ByteArray, waitPrefix: Int? = null, timeoutMs: Long = 10_000, onReply: (ByteArray?) -> Unit) {
        nonceA += 1
        val cp = channelPrefix ?: return fail("CID frame before channel opened")
        val hmac = authKeyHmac ?: return fail("CID frame without auth key HMAC")
        sendAndWait(ToaProtocol.buildCidFrame(prefix, data, cp, nonceA, hmac), waitPrefix, timeoutMs, onReply)
    }



    // --- handshake state machine -------------------------------------------------------------

    private fun startHandshake() {
        Log.d(TAG, "handshake start")
        tdiSequence()
    }

    /** TDI availability query, then each available field in order. */
    private fun tdiSequence() {
        sendPreAuth(19, byteArrayOf(1), waitPrefix = 20) { avail ->
            val availByte = avail?.firstOrNull()?.toInt() ?: 0
            requestTdiField(ToaProtocol.TDI_FIELDS.entries.toList(), availByte)
        }
    }

    private fun requestTdiField(remaining: List<Map.Entry<String, Pair<Int, Int>>>, availByte: Int) {
        val (name, field) = remaining.firstOrNull() ?: run { afterTdi(); return }
        val (bit, reqPrefix) = field
        if (!ToaProtocol.tdiIsAvailable(availByte, bit)) {
            requestTdiField(remaining.drop(1), availByte)
            return
        }
        sendPreAuth(19, byteArrayOf(reqPrefix.toByte()), waitPrefix = 20) { resp ->
            val value = resp?.drop(1)?.toByteArray() ?: ByteArray(0) // skip sub-prefix echo
            if (name == "TILE_ID") tileIdHex = ToaProtocol.bytesToHex(value)
            Log.d(TAG, "TDI $name = ${ToaProtocol.bytesToHex(value)}")
            requestTdiField(remaining.drop(1), availByte)
        }
    }

    private fun afterTdi() {
        randA = ByteArray(14).also { SecureRandom().nextBytes(it) }
        sendPreAuth(20, randA, waitPrefix = 21) { _ -> openChannel() } // randT+sresT: server verifies, we don't
    }

    private fun openChannel() {
        sendPreAuth(16, randA, waitPrefix = 18) { resp ->
            if (resp == null || resp.isEmpty()) { fail("no OPEN_CHANNEL response"); return@sendPreAuth }
            channelPrefix = resp[0]
            channelData = resp.copyOfRange(1, resp.size)
            authKeyHmac = ToaProtocol.generateHmac(
                authKey, randA, channelData, byteArrayOf(channelPrefix!!), localToken
            ).copyOf(16)
            acknowledgeChannel()
        }
    }

    private fun acknowledgeChannel() {
        sendCid(18, byteArrayOf(19), waitPrefix = 1) { ready -> // TOA_RSP_READY
            if (ready == null || ready.isEmpty()) { fail("no READY response"); return@sendCid }
            parseReady(ready)
            afterReady()
        }
    }

    /** [maxPayloadSize, info(3), nonceB(4 LE u32), features...] — see ring_ble._parse_ready. */
    private fun parseReady(data: ByteArray) {
        val nonceData = data.copyOfRange(1, data.size)
        features = if (nonceData.size >= 7) {
            val info = nonceData.copyOfRange(0, 3)
            val rest = nonceData.copyOfRange(7, nonceData.size)
            if (rest.isNotEmpty()) info + rest else info
        } else {
            nonceData
        }
        Log.d(TAG, "READY: features=${ToaProtocol.bytesToHex(features ?: ByteArray(0))}")
    }

    private fun afterReady() {
        when {
            ToaProtocol.featureSupported(features, "TFC") -> {
                // No explicit completion reply is guaranteed: be lenient — the first
                // unsolicited TDG chunk finishes the handshake, otherwise a short
                // timeout does (node-tile treats TFC as complete on its own).
                tfcSent = true
                sendCid(15, byteArrayOf(1)) { }
                handler.postDelayed({
                    if (phase == Phase.HANDSHAKING && !tdgDone) {
                        Log.d(TAG, "TFC: no TDG chunk, completing leniently")
                        tdgDone = true
                        afterTdg()
                    }
                }, TFC_LENIENT_TIMEOUT_MS)
            }
            ToaProtocol.featureSupported(features, "TDG") -> {
                sendCid(10, byteArrayOf(1), waitPrefix = 12) { _ ->
                    if (!tdgDone) { tdgDone = true; afterTdg() }
                }
            }
            else -> fail("neither TFC nor TDG supported")
        }
    }

    private fun afterTdg() {
        if (phase == Phase.DEAD) return
        if (ToaProtocol.featureSupported(features, "PPM")) {
            sendCid(6, ByteArray(0)) { }
        }
        if (ToaProtocol.featureSupported(features, "ADV_INT")) {
            sendCid(7, byteArrayOf(2), waitPrefix = 9) { continueAfterAdvInt() }
        } else {
            continueAfterAdvInt()
        }
    }

    private fun continueAfterAdvInt() {
        if (phase == Phase.DEAD) return
        if (ToaProtocol.featureSupported(features, "TCU")) {
            sendCid(12, byteArrayOf(3) + ToaProtocol.TCULOWDUTY, waitPrefix = 14, timeoutMs = 15_000) {
                // any response (even an error) means we may finish; a timeout is fine too
                finishAuth()
            }
        } else {
            finishAuth()
        }
    }

    /** Port of notifyAuthTripletSeen(): optional TDT/TIME/TPFS exchanges, then done. */
    private fun finishAuth() {
        if (phase == Phase.DEAD) return
        if (ToaProtocol.featureSupported(features, "TDT") && expectedTdt != null) {
            RingLog.add("subscribing TDT with ${ToaProtocol.bytesToHex(expectedTdt)}")
            sendCid(4, byteArrayOf(1) + expectedTdt) { } // subscribe to button-press events
        } else if (ToaProtocol.featureSupported(features, "TDT") && expectedTdt == null) {
            RingLog.add("tile has TDT feature but no expected_tdt_cmd_config stored!")
            Log.w(TAG, "tile has TDT feature but no expected_tdt_cmd_config stored; button events may not arrive")
        } else if (!ToaProtocol.featureSupported(features, "TDT")) {
            RingLog.add("tile does NOT support TDT feature (features=${ToaProtocol.bytesToHex(features ?: ByteArray(0))})")
        }
        if (ToaProtocol.featureSupported(features, "TIME")) {
            sendCid(13, byteArrayOf(3) + ToaProtocol.longLe(ToaProtocol.tileTimeSeconds())) { }
        }
        if (ToaProtocol.featureSupported(features, "TPFS")) {
            sendCid(5, byteArrayOf(6), waitPrefix = 7, timeoutMs = 5_000) { } // song map; timeout harmless
        }
        // node-tile sends a second TCU request after the triplet, before declaring the
        // session authenticated — mirror that (fire-and-forget; the write queue paces it).
        if (ToaProtocol.featureSupported(features, "TCU")) {
            sendCid(12, byteArrayOf(3) + ToaProtocol.TCULOWDUTY, waitPrefix = 14, timeoutMs = 15_000) { }
        }
        phase = Phase.LIVE
        RingLog.add("session LIVE (tileId=$tileIdHex)")
        Log.d(TAG, "handshake complete (tileId=$tileIdHex)")
        emitEvent(Event.Authenticated)
    }

    // --- teardown / events -------------------------------------------------------------------

    private fun teardown(reason: String) {
        if (phase == Phase.DEAD) return
        RingLog.add("teardown: $reason")
        phase = Phase.DEAD
        generation += 1
        pending.clear()
        pendingTimeouts.clear()
        handler.removeCallbacksAndMessages(null)
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
        mepCommandChar = null
        mepResponseChar = null
        Log.d(TAG, "teardown: $reason")
    }

    private fun fail(message: String) {
        if (phase == Phase.DEAD) return
        Log.w(TAG, "fail: $message")
        teardown(message)
        emitEvent(Event.Failed(message))
    }

    private fun emitEvent(event: Event) {
        mainHandler.post { onEvent(event) }
    }

    companion object {
        private const val TAG = "TileGattClient"
        private const val TFC_LENIENT_TIMEOUT_MS = 8_000L
        private val CCCD_UUID: UUID =
            UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}