package com.localtrack.app.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** A Tile the user registered manually (privateId pasted from the Tile app).
 *  [authKey] / [expectedTdt] are base64-or-hex secrets from the Tile cloud; [mac] is the
 *  BLE address, learned automatically from advertisements once the tile is in range.
 *  [tileUuid] (the cloud's `tile_uuid`, hex) enables v2 rotating-privateId matching:
 *  the scan identity cycles through 8641 HMAC-derived values that we can compute
 *  ourselves from authKey + tileUuid, so no static ID needs to be known. */
data class RegisteredTile(
    val name: String,
    val privateId: String,
    val authKey: String? = null,
    val expectedTdt: String? = null,
    val mac: String? = null,
    val tileUuid: String? = null
)

/**
 * Persisted list of registered Tiles. Stored as a JSON array in SharedPreferences —
 * small enough that Room would be overkill.
 */
class TileStore private constructor(context: Context) {

    private val sp = context.applicationContext
        .getSharedPreferences("tile_store", Context.MODE_PRIVATE)

    fun tiles(): List<RegisteredTile> {
        val raw = sp.getString(KEY, "[]") ?: "[]"
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                RegisteredTile(
                    name = o.getString("name"),
                    privateId = o.getString("privateId"),
                    authKey = o.optString("authKey").ifBlank { null },
                    expectedTdt = o.optString("expectedTdt").ifBlank { null },
                    mac = o.optString("mac").ifBlank { null },
                    tileUuid = o.optString("tileUuid").ifBlank { null }
                )
            }
        }.getOrDefault(emptyList())
    }

    /** Adds or replaces a tile. [privateId] is normalized to uppercase hex, no separators.
     *  Blank secrets on re-add keep the previously stored values (so pasting just the ID
     *  again doesn't wipe an existing auth key). */
    fun add(
        name: String,
        privateIdRaw: String,
        authKey: String? = null,
        expectedTdt: String? = null,
        tileUuidRaw: String? = null
    ): Boolean {
        val id = normalizeId(privateIdRaw)
        if (id.length < 8) return false // Tile IDs are at least 8 hex chars; reject typos early
        val uuid = tileUuidRaw?.let { normalizeId(it) }?.takeIf { it.isNotEmpty() }
        val existing = tiles().firstOrNull { it.privateId == id || (uuid != null && it.tileUuid == uuid) }
        // Drop any entry that would now be a duplicate (same ID or same cloud UUID).
        val list = tiles()
            .filterNot { it.privateId == id || (uuid != null && it.tileUuid == uuid) }
            .toMutableList()
        list.add(
            RegisteredTile(
                name = name.ifBlank { existing?.name ?: "Tile ${list.size + 1}" },
                privateId = id,
                authKey = authKey?.ifBlank { null } ?: existing?.authKey,
                expectedTdt = expectedTdt?.ifBlank { null } ?: existing?.expectedTdt,
                mac = existing?.mac, // learned MAC survives re-registration
                tileUuid = uuid ?: existing?.tileUuid
            )
        )
        save(list)
        return true
    }

    fun remove(privateId: String) {
        save(tiles().filterNot { it.privateId == privateId })
    }

    /** Updates name / expectedTdt of a registered tile in place; blank values keep the
     *  previous ones, and learned data (mac) is never touched. */
    fun update(privateId: String, name: String?, expectedTdt: String?) {
        val list = tiles()
        if (list.none { it.privateId == privateId }) return
        save(list.map {
            if (it.privateId != privateId) it else it.copy(
                name = name?.ifBlank { null } ?: it.name,
                expectedTdt = expectedTdt?.ifBlank { null } ?: it.expectedTdt
            )
        })
    }

    /** Remembers the BLE address seen for a tile (used to open GATT connections). */
    fun setMac(privateId: String, mac: String) {
        val list = tiles()
        if (list.any { it.privateId == privateId && it.mac == mac }) return
        save(list.map { if (it.privateId == privateId) it.copy(mac = mac) else it })
    }

    private fun normalizeId(raw: String): String =
        raw.uppercase().filter { it in '0'..'9' || it in 'A'..'F' }

    private fun save(list: List<RegisteredTile>) {
        val arr = JSONArray()
        list.forEach {
            val o = JSONObject().put("name", it.name).put("privateId", it.privateId)
            it.authKey?.let { k -> o.put("authKey", k) }
            it.expectedTdt?.let { t -> o.put("expectedTdt", t) }
            it.mac?.let { m -> o.put("mac", m) }
            it.tileUuid?.let { u -> o.put("tileUuid", u) }
            arr.put(o)
        }
        sp.edit().putString(KEY, arr.toString()).apply()
    }

    companion object {
        private const val KEY = "tiles"

        @Volatile private var instance: TileStore? = null

        fun get(context: Context): TileStore =
            instance ?: synchronized(this) {
                instance ?: TileStore(context).also { instance = it }
            }
    }
}