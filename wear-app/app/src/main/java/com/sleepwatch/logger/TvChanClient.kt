package com.sleepwatch.logger

import android.content.Context
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

data class TvChanStatus(
    val ok: Boolean,
    val tvActive: Boolean,
    val tvWatts: Double,
    val bulbOn: Boolean,
    val bulbWatts: Double,
    val luxOnline: Boolean,
    val luxValue: Double,
    val serverTimestamp: String,
    val lastSessionLabel: String,
    val syncedAtMs: Long,
    val syncFailed: Boolean = false
)

object TvChanClient {
    private const val PREFS = "tvchan_prefs"
    private const val KEY_OK = "ok"
    private const val KEY_TV_ACTIVE = "tv_active"
    private const val KEY_TV_WATTS = "tv_watts"
    private const val KEY_BULB_ON = "bulb_on"
    private const val KEY_BULB_WATTS = "bulb_watts"
    private const val KEY_LUX_ONLINE = "lux_online"
    private const val KEY_LUX_VALUE = "lux_value"
    private const val KEY_SERVER_TS = "server_ts"
    private const val KEY_LAST_SESSION = "last_session"
    private const val KEY_SYNCED_AT = "synced_at_ms"

    const val STATUS_URL = "https://tv.usdollar.win/api/status"
    const val SESSIONS_URL = "https://tv.usdollar.win/api/tv-sessions?limit=1"
    const val CONTROL_URL = "https://tv.usdollar.win/api/control"

    fun getCached(ctx: Context): TvChanStatus {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return TvChanStatus(
            ok = p.getBoolean(KEY_OK, false),
            tvActive = p.getBoolean(KEY_TV_ACTIVE, false),
            tvWatts = p.getFloat(KEY_TV_WATTS, 0f).toDouble(),
            bulbOn = p.getBoolean(KEY_BULB_ON, false),
            bulbWatts = p.getFloat(KEY_BULB_WATTS, 0f).toDouble(),
            luxOnline = p.getBoolean(KEY_LUX_ONLINE, false),
            luxValue = p.getFloat(KEY_LUX_VALUE, 0f).toDouble(),
            serverTimestamp = p.getString(KEY_SERVER_TS, "") ?: "",
            lastSessionLabel = p.getString(KEY_LAST_SESSION, "") ?: "",
            syncedAtMs = p.getLong(KEY_SYNCED_AT, 0L),
            syncFailed = false
        )
    }

    private fun save(ctx: Context, s: TvChanStatus) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            putBoolean(KEY_OK, s.ok)
            putBoolean(KEY_TV_ACTIVE, s.tvActive)
            putFloat(KEY_TV_WATTS, s.tvWatts.toFloat())
            putBoolean(KEY_BULB_ON, s.bulbOn)
            putFloat(KEY_BULB_WATTS, s.bulbWatts.toFloat())
            putBoolean(KEY_LUX_ONLINE, s.luxOnline)
            putFloat(KEY_LUX_VALUE, s.luxValue.toFloat())
            putString(KEY_SERVER_TS, s.serverTimestamp)
            putString(KEY_LAST_SESSION, s.lastSessionLabel)
            putLong(KEY_SYNCED_AT, s.syncedAtMs)
            apply()
        }
    }

    /**
     * Reads the current live Bulb (Tapo B) state, toggles it via POST /api/control,
     * then re-fetches confirmed live status from tv.usdollar.win.
     * Returns Pair(latestStatus, toggleSucceeded).
     */
    fun toggleBulbAndRefresh(ctx: Context): Pair<TvChanStatus, Boolean> {
        val current = fetchAndCache(ctx)
        if (!current.ok || current.syncFailed) {
            return Pair(current, false)
        }
        val desiredOn = !current.bulbOn
        val payload = JSONObject().apply {
            put("target", "tapo_b")
            put("state", desiredOn)
        }.toString()
        val res = httpPostJson(CONTROL_URL, payload, connectTimeoutMs = 4000, readTimeoutMs = 7000)
        val ok = res?.optBoolean("ok", false) == true
        val refreshed = fetchAndCache(ctx)
        return Pair(refreshed, ok)
    }

    fun fetchAndCache(ctx: Context, connectTimeoutMs: Int = 3500, readTimeoutMs: Int = 4500): TvChanStatus {
        val statusJson = httpGetJson(STATUS_URL, connectTimeoutMs, readTimeoutMs)
            ?: return getCached(ctx).copy(syncFailed = true)

        val tapoA = statusJson.optJSONObject("tapo_a")
        val tapoB = statusJson.optJSONObject("tapo_b")
        val light = statusJson.optJSONObject("camera_light")
        val auto = statusJson.optJSONObject("automation")

        val tvWatts = tapoA?.optDouble("watts", 0.0) ?: 0.0
        val onMin = auto?.optDouble("on_threshold_watts", 40.0) ?: 40.0
        val onMax = auto?.optDouble("on_max_watts", 120.0) ?: 120.0
        val tvActive = tvWatts >= onMin && tvWatts <= onMax

        val bulbOn = tapoB?.optBoolean("relay_on", false) ?: false
        val bulbWatts = tapoB?.optDouble("watts", 0.0) ?: 0.0
        val luxOnline = light?.optBoolean("online", false) ?: false
        val luxVal = light?.optDouble("value", 0.0) ?: 0.0
        val ts = statusJson.optString("timestamp", "")

        val sessionLabel = fetchLatestSessionLabel(connectTimeoutMs, readTimeoutMs)
            ?: getCached(ctx).lastSessionLabel

        val result = TvChanStatus(
            ok = true,
            tvActive = tvActive,
            tvWatts = tvWatts,
            bulbOn = bulbOn,
            bulbWatts = bulbWatts,
            luxOnline = luxOnline,
            luxValue = luxVal,
            serverTimestamp = ts,
            lastSessionLabel = sessionLabel,
            syncedAtMs = System.currentTimeMillis(),
            syncFailed = false
        )
        save(ctx, result)
        return result
    }

    private fun fetchLatestSessionLabel(connectTimeoutMs: Int, readTimeoutMs: Int): String? {
        val json = httpGetJson(SESSIONS_URL, connectTimeoutMs, readTimeoutMs) ?: return null
        val items = json.optJSONArray("items") ?: return null
        if (items.length() == 0) return ""
        val first = items.optJSONObject(0) ?: return ""
        val active = first.optBoolean("active", false)
        val started = extractHHmm(first.optString("started_at", ""))
        val ended = extractHHmm(first.optString("ended_at", ""))
        val durSec = first.optLong("duration_seconds", 0L)
        val durLabel = formatDuration(durSec)
        return if (active) {
            if (started.isNotEmpty()) "ON since $started ($durLabel)" else "ON NOW ($durLabel)"
        } else {
            if (started.isNotEmpty() && ended.isNotEmpty()) {
                "Last $started–$ended ($durLabel)"
            } else {
                ""
            }
        }
    }

    private fun extractHHmm(ts: String): String {
        val spaceIdx = ts.indexOf(' ')
        if (spaceIdx >= 0 && ts.length >= spaceIdx + 6) {
            return ts.substring(spaceIdx + 1, spaceIdx + 6)
        }
        return ""
    }

    private fun formatDuration(totalSeconds: Long): String {
        val mins = (totalSeconds.coerceAtLeast(0L) / 60L).toInt()
        if (mins < 1) return "<1m"
        val h = mins / 60
        val m = mins % 60
        return when {
            h > 0 && m > 0 -> "${h}h${m}m"
            h > 0 -> "${h}h"
            else -> "${m}m"
        }
    }

    private fun httpGetJson(urlStr: String, connectTimeoutMs: Int, readTimeoutMs: Int): JSONObject? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("Accept", "application/json")
        }
        return try {
            if (conn.responseCode in 200..299) {
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                JSONObject(body)
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun httpPostJson(urlStr: String, bodyStr: String, connectTimeoutMs: Int, readTimeoutMs: Int): JSONObject? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
        }
        return try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(bodyStr) }
            if (conn.responseCode in 200..299) {
                val resp = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                JSONObject(resp)
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }
}
