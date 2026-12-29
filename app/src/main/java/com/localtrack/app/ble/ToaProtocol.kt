package com.localtrack.app.ble

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Pure Tile TOA/MEP protocol helpers — Kotlin port of jose1711's toa_protocol.py
 * (itself a port of node-tile and the decompiled Tile app). Verified against the
 * original Python reference, which was tested live on 5 trackers.
 */
object ToaProtocol {

    // --- GATT constants -------------------------------------------------------------

    val FEED_SERVICE: UUID = UUID.fromString("0000feed-0000-1000-8000-00805f9b34fb")
    val MEP_COMMAND_CHAR: UUID = UUID.fromString("9d410018-35d6-f4dd-ba60-e7bd8dc491c0")
    val MEP_RESPONSE_CHAR: UUID = UUID.fromString("9d410019-35d6-f4dd-ba60-e7bd8dc491c0")
    val TILE_ID_CHAR: UUID = UUID.fromString("9d410007-35d6-f4dd-ba60-e7bd8dc491c0")

    /** Pre-auth (connectionless) frames may only use these TOA prefixes. */
    val PRE_AUTH_PREFIXES = setOf(16, 19, 20, 21)

    /** TOA prefix -> response name (for logging/dispatch). */
    val TOA_RSP = mapOf(
        1 to "READY", 6 to "TDT", 7 to "SONG", 8 to "PPM", 9 to "ADV_INT", 10 to "TKA",
        12 to "TDG", 14 to "TCU", 15 to "TIME", 18 to "OPEN_CHANNEL", 19 to "CLOSE_CHANNEL",
        20 to "TDI", 21 to "AUTHENTICATE", 25 to "TRM", 27 to "ASSOCIATE"
    )

    // --- Crypto ------------------------------------------------------------------

    /** HMAC-SHA256 over concatenation of parts, zero-padded to 32 bytes (Tile's CryptoUtils.generateHmac). */
    fun generateHmac(secret: ByteArray, vararg parts: ByteArray): ByteArray {
        val msg = parts.fold(ByteArray(0)) { acc, p -> acc + p }
        require(msg.size <= 32) { "msg > 32 B" }
        val padded = msg.copyOf(32) // zero-pad to 32 B like Python's ljust(32, b"\0")
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return mac.doFinal(padded)
    }

    /** 8-byte signed little-endian (struct "<q"). */
    fun longLe(n: Long): ByteArray {
        val b = ByteArray(8)
        var v = n
        for (i in 0 until 8) {
            b[i] = (v and 0xFF).toByte()
            v = v ushr 8
        }
        return b
    }

    /** 2-byte unsigned little-endian (struct "<H"). */
    fun shortLe(n: Int): ByteArray = byteArrayOf((n and 0xFF).toByte(), ((n ushr 8) and 0xFF).toByte())

    // --- Frames --------------------------------------------------------------------

    /** Pre-auth frame: [0x00, localToken(4), prefix, data...]. */
    fun buildPreAuthFrame(prefix: Int, data: ByteArray, localToken: ByteArray): ByteArray {
        require(prefix in PRE_AUTH_PREFIXES) { "invalid preAuth prefix $prefix" }
        require(localToken.size == 4)
        return byteArrayOf(0) + localToken + byteArrayOf(prefix.toByte()) + data
    }

    /**
     * CID frame: [channelPrefix, toaPrefix, data..., MIC[:4]].
     * MIC = HMAC-SHA256(authKeyHmac, longLe(nonceA) + 0x01 + len(payload) + payload)[:4],
     * where payload = [toaPrefix] + data (zero-padded to 32 B before hashing).
     */
    fun buildCidFrame(
        prefix: Int,
        data: ByteArray,
        channelPrefix: Byte,
        nonceA: Long,
        authKeyHmac: ByteArray
    ): ByteArray {
        val payload = byteArrayOf(prefix.toByte()) + data
        val micInput = longLe(nonceA) + byteArrayOf(1, payload.size.toByte()) + payload
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(authKeyHmac, "HmacSHA256"))
        val mic = mac.doFinal(micInput.copyOf(32)).copyOf(4)
        return byteArrayOf(channelPrefix) + payload + mic
    }

    // --- Response parsing ------------------------------------------------------------

    enum class FrameKind { CONNECTIONLESS, CID, BROADCAST, INVALID }

    data class MepFrame(val kind: FrameKind, val toaPrefix: Int?, val data: ByteArray)

    /** Port of ToaMepProcessor.getResponseType + createTransaction. */
    fun parseMepResponse(raw: ByteArray, localToken: ByteArray, channelPrefix: Byte?): MepFrame {
        if (raw.isEmpty()) return MepFrame(FrameKind.INVALID, null, ByteArray(0))
        val prefix = raw[0]
        if (prefix == 0.toByte()) {
            if (raw.size < 5) return MepFrame(FrameKind.INVALID, null, ByteArray(0))
            val first4 = raw.copyOfRange(1, 5)
            val isBroadcast = first4.contentEquals(byteArrayOf(-1, -1, -1, -1)) ||
                first4.contentEquals(localToken)
            if (!isBroadcast) return MepFrame(FrameKind.INVALID, null, ByteArray(0))
            val toa = raw.copyOfRange(5, raw.size)
            return MepFrame(
                FrameKind.CONNECTIONLESS,
                if (toa.isNotEmpty()) toa[0].toInt() and 0xFF else null,
                if (toa.isNotEmpty()) toa.copyOfRange(1, toa.size) else ByteArray(0)
            )
        }
        if (prefix == 1.toByte()) {
            // BROADCAST_RESPONSE (node-tile ToaMepProcessor): byte 0 is the MEP type,
            // remainder is a TOA frame; trailing 4 bytes are MIC, stripped by cleanToaBytes.
            val toa = raw.copyOfRange(1, raw.size)
            return MepFrame(
                FrameKind.BROADCAST,
                if (toa.isNotEmpty()) toa[0].toInt() and 0xFF else null,
                if (toa.isNotEmpty()) toa.copyOfRange(1, toa.size) else ByteArray(0)
            )
        }
        if (channelPrefix != null && prefix == channelPrefix) {
            val toa = raw.copyOfRange(1, raw.size)
            return MepFrame(
                FrameKind.CID,
                if (toa.isNotEmpty()) toa[0].toInt() and 0xFF else null,
                if (toa.isNotEmpty()) toa.copyOfRange(1, toa.size) else ByteArray(0)
            )
        }
        return MepFrame(FrameKind.INVALID, null, ByteArray(0))
    }

    /** CID and BROADCAST frames carry a trailing 4-byte HMAC-MIC that must be stripped. */
    fun cleanToaBytes(isConnectionless: Boolean, data: ByteArray): ByteArray {
        if (isConnectionless) return data
        return if (data.size >= 4) data.copyOfRange(0, data.size - 4) else data
    }

    // --- TDI fields ------------------------------------------------------------------

    /** name -> (availabilityBit, requestPrefix). */
    val TDI_FIELDS = mapOf(
        "TILE_ID" to (0 to 2),
        "FIRMWARE" to (1 to 3),
        "MODEL" to (2 to 4),
        "HARDWARE" to (3 to 5)
    )

    fun tdiIsAvailable(availByte: Int, bitIndex: Int): Boolean =
        availByte and (1 shl bitIndex) != 0

    // --- Features bitmap (from TOA_RSP_READY) -----------------------------------------

    /** name -> (byteLocation, bitLocation). */
    val FEATURES = mapOf(
        "TOFU" to (0 to 0), "BDADDR" to (0 to 1), "TDT" to (0 to 2), "SONG" to (0 to 3),
        "PPM" to (0 to 4), "ADV_INT" to (0 to 5), "OLD_TKA" to (0 to 6), "TAC" to (0 to 7),
        "TKA" to (1 to 1), "TDG" to (1 to 2), "TMD" to (1 to 3), "TCU" to (1 to 4),
        "TIME" to (1 to 5), "TEST" to (1 to 6), "TMA" to (1 to 7),
        "TFC" to (2 to 0), "TPFS" to (2 to 1), "TRM" to (2 to 5), "TPC" to (2 to 6),
        "TPI" to (3 to 0), "TSD" to (3 to 1), "TUC" to (3 to 2)
    )

    fun featureSupported(features: ByteArray?, name: String): Boolean {
        if (features == null || features.isEmpty()) return false
        val (byteLoc0, bitLoc) = FEATURES[name] ?: return false
        var byteLoc = byteLoc0
        if (byteLoc > 2) byteLoc += 1 // gap, same as ToaProcessor.isToaFeatureSupported
        if (byteLoc >= features.size) return false
        return features[byteLoc].toInt() and (1 shl bitLoc) != 0
    }

    // --- Misc constants ------------------------------------------------------------------

    val VOLUME_MED = byteArrayOf(1, 2)

    /** TCU low-duty params: <HHHH> 288, 304, 4, 600 (conn interval / latency / timeout). */
    val TCULOWDUTY: ByteArray =
        shortLe(288) + shortLe(304) + shortLe(4) + shortLe(600)

    /** Unix epoch minus Tile's reference epoch (1451606400 = 2016-01-01). */
    fun tileTimeSeconds(): Long = System.currentTimeMillis() / 1000L - 1451606400L

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim().replace(":", "").replace(" ", "")
        require(clean.length % 2 == 0) { "hex string must have even length" }
        return ByteArray(clean.length / 2) { i ->
            ((Character.digit(clean[2 * i], 16) shl 4) + Character.digit(clean[2 * i + 1], 16)).toByte()
        }
    }

    fun bytesToHex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
}