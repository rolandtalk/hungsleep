package com.sleepwatch.logger

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

object AppPrefs {
    private const val PREFS = "sleep_logger_prefs"
    private const val KEY_SERVER_URL = "server_url"
    private const val KEY_RAW_MODE = "raw_mode"
    private const val KEY_AUTO_LOGGING = "auto_logging"
    private const val KEY_LAST_SYNC = "last_sync"
    private const val KEY_TOTAL_REST_MIN = "cached_total_rest_min"
    private const val KEY_MAIN_SLEEP_MIN = "cached_main_sleep_min"
    private const val KEY_NAP_MIN = "cached_nap_min"
    private const val KEY_NAP_COUNT = "cached_nap_count"
    private const val KEY_MIN_SLEEP_HR = "cached_min_sleep_hr"
    private const val KEY_READINESS_SCORE = "cached_readiness_score"
    private const val KEY_READINESS_LABEL = "cached_readiness_label"
    private const val KEY_READINESS_LEVEL = "cached_readiness_level"
    private const val KEY_HRV_RMSSD = "cached_hrv_rmssd"
    private const val KEY_BOUTS_JSON = "cached_bouts_json"
    private const val KEY_SUMMARY_SYNCED_MS = "cached_summary_synced_ms"
    const val DEFAULT_SERVER_URL = "https://hungsleep.usdollar.win"

    fun getServerUrl(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_SERVER_URL, DEFAULT_SERVER_URL)
            ?.trimEnd('/') ?: DEFAULT_SERVER_URL

    fun setServerUrl(ctx: Context, url: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_SERVER_URL, url.trim().trimEnd('/')).apply()
    }

    fun isRawModeEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_RAW_MODE, false)

    fun setRawModeEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_RAW_MODE, enabled).apply()
    }

    fun isAutoLoggingEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUTO_LOGGING, true)

    fun setAutoLoggingEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AUTO_LOGGING, enabled).apply()
    }

    fun getLastSyncMessage(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LAST_SYNC, "never") ?: "never"

    fun setLastSyncMessage(ctx: Context, msg: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_LAST_SYNC, msg).apply()
    }

    fun saveRestSummary(
        ctx: Context,
        totalRestMin: Double,
        mainSleepMin: Double,
        napMin: Double,
        napCount: Int,
        minSleepHr: Double?,
        readinessScore: Int? = null,
        readinessLabel: String = "--",
        readinessLevel: String = "no_data",
        hrvRmssdMs: Double? = null,
        boutsJson: String = "[]"
    ) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            putFloat(KEY_TOTAL_REST_MIN, totalRestMin.toFloat())
            putFloat(KEY_MAIN_SLEEP_MIN, mainSleepMin.toFloat())
            putFloat(KEY_NAP_MIN, napMin.toFloat())
            putInt(KEY_NAP_COUNT, napCount)
            if (minSleepHr != null) putFloat(KEY_MIN_SLEEP_HR, minSleepHr.toFloat()) else remove(KEY_MIN_SLEEP_HR)
            if (readinessScore != null) putInt(KEY_READINESS_SCORE, readinessScore) else remove(KEY_READINESS_SCORE)
            putString(KEY_READINESS_LABEL, readinessLabel)
            putString(KEY_READINESS_LEVEL, readinessLevel)
            if (hrvRmssdMs != null) putFloat(KEY_HRV_RMSSD, hrvRmssdMs.toFloat()) else remove(KEY_HRV_RMSSD)
            putString(KEY_BOUTS_JSON, boutsJson)
            putLong(KEY_SUMMARY_SYNCED_MS, System.currentTimeMillis())
            apply()
        }
    }

    fun getRestSummary(ctx: Context): CachedRestSummary {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val minHr = if (p.contains(KEY_MIN_SLEEP_HR)) p.getFloat(KEY_MIN_SLEEP_HR, 0f).toDouble() else null
        val rScore = if (p.contains(KEY_READINESS_SCORE)) p.getInt(KEY_READINESS_SCORE, 0) else null
        val hrv = if (p.contains(KEY_HRV_RMSSD)) p.getFloat(KEY_HRV_RMSSD, 0f).toDouble() else null
        val boutsList = mutableListOf<CachedRestBout>()
        try {
            val arr = JSONArray(p.getString(KEY_BOUTS_JSON, "[]") ?: "[]")
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                boutsList.add(
                    CachedRestBout(
                        start = o.optString("start", "--:--"),
                        end = o.optString("end", "--:--"),
                        durMin = o.optDouble("dur_min", 0.0),
                        kind = o.optString("kind", "nap"),
                        avgHr = if (o.isNull("avg_hr")) null else o.optDouble("avg_hr")
                    )
                )
            }
        } catch (_: Exception) {
        }
        return CachedRestSummary(
            totalRestMin = p.getFloat(KEY_TOTAL_REST_MIN, 0f).toDouble(),
            mainSleepMin = p.getFloat(KEY_MAIN_SLEEP_MIN, 0f).toDouble(),
            napMin = p.getFloat(KEY_NAP_MIN, 0f).toDouble(),
            napCount = p.getInt(KEY_NAP_COUNT, 0),
            minSleepHr = minHr,
            readinessScore = rScore,
            readinessLabel = p.getString(KEY_READINESS_LABEL, "--") ?: "--",
            readinessLevel = p.getString(KEY_READINESS_LEVEL, "no_data") ?: "no_data",
            hrvRmssdMs = hrv,
            bouts = boutsList,
            syncedAtMs = p.getLong(KEY_SUMMARY_SYNCED_MS, 0L)
        )
    }
}

data class CachedRestBout(
    val start: String,
    val end: String,
    val durMin: Double,
    val kind: String,
    val avgHr: Double?
)

data class CachedRestSummary(
    val totalRestMin: Double,
    val mainSleepMin: Double,
    val napMin: Double,
    val napCount: Int,
    val minSleepHr: Double?,
    val readinessScore: Int? = null,
    val readinessLabel: String = "--",
    val readinessLevel: String = "no_data",
    val hrvRmssdMs: Double? = null,
    val bouts: List<CachedRestBout> = emptyList(),
    val syncedAtMs: Long = 0L
)

data class SyncResult(
    val ok: Boolean,
    val epochsUploaded: Int,
    val rawFilesUploaded: Int,
    val message: String
)

class SyncClient(private val context: Context, private val store: LocalStore) {

    private val deviceId: String = "${Build.MODEL.replace(" ", "_")}_${Build.DEVICE}"

    companion object {
        fun isOnCharger(ctx: Context): Boolean {
            val status = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val plugged = status?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
            return plugged != 0
        }

        fun fetchAndCacheRestSummary(ctx: Context, baseUrl: String = AppPrefs.getServerUrl(ctx)): Boolean {
            val today = android.text.format.DateFormat.format("yyyy-MM-dd", System.currentTimeMillis()).toString()
            val conn = (URL("$baseUrl/api/watch-summary?date=$today").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 7000
            }
            return try {
                if (conn.responseCode in 200..299) {
                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val json = JSONObject(body)
                    val minHr = if (json.isNull("min_sleep_hr")) null else json.optDouble("min_sleep_hr")
                    val rScore = if (json.isNull("readiness_score")) null else json.optInt("readiness_score")
                    val hrv = if (json.isNull("hrv_rmssd_ms")) null else json.optDouble("hrv_rmssd_ms")
                    val boutsArr = json.optJSONArray("bouts") ?: JSONArray()
                    AppPrefs.saveRestSummary(
                        ctx,
                        totalRestMin = json.optDouble("total_rest_min", 0.0),
                        mainSleepMin = json.optDouble("main_sleep_min", 0.0),
                        napMin = json.optDouble("nap_min", 0.0),
                        napCount = json.optInt("nap_count", 0),
                        minSleepHr = minHr,
                        readinessScore = rScore,
                        readinessLabel = json.optString("readiness_label", "--"),
                        readinessLevel = json.optString("readiness_level", "no_data"),
                        hrvRmssdMs = hrv,
                        boutsJson = boutsArr.toString()
                    )
                    true
                } else {
                    false
                }
            } catch (_: Exception) {
                false
            } finally {
                conn.disconnect()
            }
        }
    }

    fun syncAll(activeRawFile: File?, uploadRaw: Boolean = isOnCharger(context)): SyncResult {
        val baseUrl = AppPrefs.getServerUrl(context)
        var totalEpochs = 0
        var totalRaw = 0

        try {
            // 1. Always upload lightweight 30s epochs (now including HRV RMSSD/SDNN/IBI) in batches of 300
            while (true) {
                val batch = store.getPendingEpochs(300)
                if (batch.isEmpty()) break
                val payload = JSONObject().apply {
                    put("device_id", deviceId)
                    put("model", Build.MODEL)
                    put("epochs", JSONArray().apply {
                        for (item in batch) {
                            val r = item.record
                            put(JSONObject().apply {
                                put("ts_start_ms", r.tsStartMs)
                                put("ts_end_ms", r.tsEndMs)
                                put("enmo_mg", r.enmoMg)
                                put("acc_std_mg", r.accStdMg)
                                put("angle_z_deg", r.angleZDeg)
                                put("angle_z_change_deg", r.angleZChangeDeg)
                                if (r.hrMean != null) put("hr_mean", r.hrMean) else put("hr_mean", JSONObject.NULL)
                                if (r.hrMin != null) put("hr_min", r.hrMin) else put("hr_min", JSONObject.NULL)
                                if (r.hrMax != null) put("hr_max", r.hrMax) else put("hr_max", JSONObject.NULL)
                                put("hr_samples", r.hrSamples)
                                put("on_body", r.onBody)
                                put("acc_samples", r.accSamples)
                                if (r.hrvRmssdMs != null) put("hrv_rmssd_ms", r.hrvRmssdMs) else put("hrv_rmssd_ms", JSONObject.NULL)
                                if (r.hrvSdnnMs != null) put("hrv_sdnn_ms", r.hrvSdnnMs) else put("hrv_sdnn_ms", JSONObject.NULL)
                                put("ibi_samples", r.ibiSamples)
                            })
                        }
                    })
                }

                val code = postJson("$baseUrl/api/ingest/epochs", payload.toString())
                if (code !in 200..299) {
                    val msg = "HTTP $code uploading epochs"
                    AppPrefs.setLastSyncMessage(context, msg)
                    return SyncResult(false, totalEpochs, totalRaw, msg)
                }
                store.markEpochsSynced(batch.map { it.id })
                totalEpochs += batch.size
            }

            // 2. Upload completed raw 25 Hz .jsonl.gz files ONLY when on charging base (or forced)
            val rawFiles = store.listCompletedRawFiles(activeRawFile)
            var deferredRaw = 0
            if (uploadRaw) {
                for (file in rawFiles) {
                    val encodedName = URLEncoder.encode(file.name, "UTF-8")
                    val encodedDev = URLEncoder.encode(deviceId, "UTF-8")
                    val code = postFile(
                        "$baseUrl/api/ingest/raw?device_id=$encodedDev&filename=$encodedName",
                        file
                    )
                    if (code in 200..299) {
                        file.delete()
                        totalRaw++
                    } else {
                        val msg = "HTTP $code uploading ${file.name}"
                        AppPrefs.setLastSyncMessage(context, msg)
                        return SyncResult(false, totalEpochs, totalRaw, msg)
                    }
                }
            } else {
                deferredRaw = rawFiles.size
            }

            // 3. Pull lightweight Sleep / Nap / Readiness / Sessions summary back from server for the 'HungSleep' Tile
            fetchAndCacheRestSummary(context, baseUrl)

            val timeStr = android.text.format.DateFormat.format("HH:mm:ss", System.currentTimeMillis())
            val rawNote = if (deferredRaw > 0) "${deferredRaw}raw@base" else "+${totalRaw}raw"
            val msg = "OK $timeStr (+${totalEpochs}ep, $rawNote)"
            AppPrefs.setLastSyncMessage(context, msg)
            return SyncResult(true, totalEpochs, totalRaw, msg)
        } catch (e: Exception) {
            val msg = "Err: ${e.javaClass.simpleName}: ${e.message ?: "offline"}"
            AppPrefs.setLastSyncMessage(context, msg)
            return SyncResult(false, totalEpochs, totalRaw, msg)
        }
    }

    private fun postJson(urlStr: String, body: String): Int {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8000
            readTimeout = 15000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        return try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
            conn.responseCode
        } finally {
            conn.disconnect()
        }
    }

    private fun postFile(urlStr: String, file: File): Int {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10000
            readTimeout = 30000
            doOutput = true
            setRequestProperty("Content-Type", "application/gzip")
            setFixedLengthStreamingMode(file.length())
        }
        return try {
            file.inputStream().use { input ->
                conn.outputStream.use { output -> input.copyTo(output) }
            }
            conn.responseCode
        } finally {
            conn.disconnect()
        }
    }
}
