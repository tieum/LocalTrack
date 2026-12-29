package com.localtrack.app.ble

import android.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Derivation of the Tile privateId, version 2 (rotating identity).
 * Verified against the decompiled Tile app 2.148.0 and live-tested
 * (see tile-ref/protocol-notes.md):
 *
 *   seed      = HMAC-SHA256(authKey, pad32(tileId[8] || "identity"))[:16]
 *   privateId = HMAC-SHA256(seed,    pad32(uint32 LE ctr))[:8],  ctr = 0..8640
 *
 * The FEED service data is [version=0x02][flags][privateId 8 B]. A scanner holding
 * authKey + tileUuid can precompute all 8641 identities (~ms) and match advertisements
 * against them — no static ID needs to be known.
 */
object TilePrivateIds {

    const val COUNTER_MAX = 8641 // ctr = 0..8640 inclusive (90-day cycle, +1 per 15 min)
    const val VERSION_HASHED = 2

    /**
     * All candidate private IDs for one tile: hex(privateId) -> counter.
     * NOTE: keyed by hex STRING, not ByteArray — Kotlin HashMap lookups use equals(),
     * and ByteArray does not override it (reference equality), so a freshly extracted
     * ID array would never match an identical stored one.
     */
    fun candidates(authKey: ByteArray, tileId: ByteArray): Map<String, Int> {
        require(tileId.size == 8) { "tileId must be 8 bytes (decoded tile_uuid)" }
        val seed = hmac(authKey, pad32(tileId + "identity".toByteArray()))
            .copyOf(16)
        val out = HashMap<String, Int>(COUNTER_MAX * 2)
        val ctrBytes = ByteArray(4)
        for (ctr in 0 until COUNTER_MAX) {
            ctrBytes[0] = (ctr and 0xFF).toByte()
            ctrBytes[1] = ((ctr ushr 8) and 0xFF).toByte()
            ctrBytes[2] = ((ctr ushr 16) and 0xFF).toByte()
            ctrBytes[3] = ((ctr ushr 24) and 0xFF).toByte()
            out[hmac(seed, pad32(ctrBytes)).copyOf(8).joinToString("") { "%02X".format(it) }] = ctr
        }
        return out
    }

    /** Extracts the privateId from FEED service data; null if not a v2 advertisement. */
    fun extract(serviceData: ByteArray): ByteArray? {
        if (serviceData.size < 10 || serviceData[0] != VERSION_HASHED.toByte()) return null
        return serviceData.copyOfRange(2, 10)
    }

    /** Accepts hex (even length) or base64; returns null if neither decodes. */
    fun decodeSecret(raw: String): ByteArray? {
        val s = raw.trim().replace(Regex("\\s"), "")
        return runCatching {
            if (s.isNotEmpty() && s.length % 2 == 0 && s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            } else {
                Base64.decode(s, Base64.DEFAULT)
            }
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    /** Decodes a tile_uuid hex string (16 hex chars, e.g. "0123456789abcdef") to its 8 bytes. */
    fun decodeTileUuid(raw: String): ByteArray? {
        val s = raw.trim().uppercase()
        if (s.length != 16 || s.any { it !in '0'..'9' && it !in 'A'..'F' }) return null
        return s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }

    private fun hmac(key: ByteArray, msg: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(msg)
        }

    /** Zero-pads to 32 bytes (the app's HMAC message size). */
    private fun pad32(data: ByteArray): ByteArray =
        if (data.size >= 32) data.copyOf(32) else ByteArray(32).also { data.copyInto(it) }
}