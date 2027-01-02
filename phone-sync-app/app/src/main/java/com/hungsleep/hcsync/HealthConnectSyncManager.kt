package com.hungsleep.hcsync

import android.content.Context
import android.os.Build
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.RespiratoryRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SkinTemperatureRecord
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.temporal.ChronoUnit

data class SyncSummary(
    val ok: Boolean,
    val message: String,
    val hrvCount: Int = 0,
    val spo2Count: Int = 0,
    val brCount: Int = 0,
    val tempCount: Int = 0,
    val rhrCount: Int = 0,
    val latestHrv: Double? = null,
    val latestSpo2: Double? = null,
    val latestBr: Double? = null,
    val latestTemp: Double? = null,
    val syncedAtMs: Long = 0L,
)

object HealthConnectSyncManager {
    const val DEFAULT_ENDPOINT = "https://hungsleep.usdollar.win/api/health-connect/sync"
    private const val PREFS = "hungsleep_hc_prefs"
    private const val KEY_ENDPOINT = "endpoint"
    private const val KEY_AUTO_SYNC = "auto_sync"
    private const val KEY_LAST_SYNC_MS = "last_sync_ms"
    private const val KEY_LAST_MSG = "last_msg"
    private const val KEY_LAST_HRV = "last_hrv"
    private const val KEY_LAST_SPO2 = "last_spo2"
    private const val KEY_LAST_BR = "last_br"
    private const val KEY_LAST_TEMP = "last_temp"

    val CORE_PERMISSIONS: Set<String> = setOf(
        HealthPermission.getReadPermission(HeartRateVariabilityRmssdRecord::class),
        HealthPermission.getReadPermission(OxygenSaturationRecord::class),
        HealthPermission.getReadPermission(RespiratoryRateRecord::class),
        HealthPermission.getReadPermission(SkinTemperatureRecord::class),
        HealthPermission.getReadPermission(RestingHeartRateRecord::class),
    )

    val ALL_PERMISSIONS: Set<String> = CORE_PERMISSIONS + setOf(
        HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND,
    )

    fun getEndpoint(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ENDPOINT, DEFAULT_ENDPOINT) ?: DEFAULT_ENDPOINT

    fun isAutoSyncEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_SYNC, true)

    fun setAutoSyncEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AUTO_SYNC, enabled).apply()
    }

    fun getLastCached(ctx: Context): SyncSummary {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val ts = p.getLong(KEY_LAST_SYNC_MS, 0L)
        return SyncSummary(
            ok = ts > 0L,
            message = p.getString(KEY_LAST_MSG, "Not synced yet") ?: "Not synced yet",
            latestHrv = if (p.contains(KEY_LAST_HRV)) p.getFloat(KEY_LAST_HRV, 0f).toDouble() else null,
            latestSpo2 = if (p.contains(KEY_LAST_SPO2)) p.getFloat(KEY_LAST_SPO2, 0f).toDouble() else null,
            latestBr = if (p.contains(KEY_LAST_BR)) p.getFloat(KEY_LAST_BR, 0f).toDouble() else null,
            latestTemp = if (p.contains(KEY_LAST_TEMP)) p.getFloat(KEY_LAST_TEMP, 0f).toDouble() else null,
            syncedAtMs = ts,
        )
    }

    private fun saveCached(ctx: Context, s: SyncSummary) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            if (s.syncedAtMs > 0L) putLong(KEY_LAST_SYNC_MS, s.syncedAtMs)
            putString(KEY_LAST_MSG, s.message)
            if (s.latestHrv != null) putFloat(KEY_LAST_HRV, s.latestHrv.toFloat())
            if (s.latestSpo2 != null) putFloat(KEY_LAST_SPO2, s.latestSpo2.toFloat())
            if (s.latestBr != null) putFloat(KEY_LAST_BR, s.latestBr.toFloat())
            if (s.latestTemp != null) putFloat(KEY_LAST_TEMP, s.latestTemp.toFloat())
            apply()
        }
    }

    suspend fun syncDays(ctx: Context, lookbackDays: Long = 14L): SyncSummary = withContext(Dispatchers.IO) {
        val sdkStatus = HealthConnectClient.getSdkStatus(ctx)
        if (sdkStatus != HealthConnectClient.SDK_AVAILABLE) {
            return@withContext SyncSummary(false, "Health Connect is not available on this phone.")
        }

        val client = HealthConnectClient.getOrCreate(ctx)
        val granted = try {
            client.permissionController.getGrantedPermissions()
        } catch (e: Exception) {
            return@withContext SyncSummary(false, "Cannot read Health Connect permissions: ${e.message}")
        }

        val end = Instant.now()
        val start = end.minus(lookbackDays, ChronoUnit.DAYS)
        val filter = TimeRangeFilter.between(start, end)

        val recordsJson = JSONArray()
        var hrvCount = 0
        var spo2Count = 0
        var brCount = 0
        var tempCount = 0
        var rhrCount = 0
        var latestHrv: Double? = null
        var latestSpo2: Double? = null
        var latestBr: Double? = null
        var latestTemp: Double? = null

        fun addRec(tsMs: Long, metric: String, value: Double, source: String) {
            recordsJson.put(
                JSONObject().apply {
                    put("ts_ms", tsMs)
                    put("metric", metric)
                    put("value", value)
                    put("source", source)
                }
            )
        }

        // 1. HRV (RMSSD)
        if (HealthPermission.getReadPermission(HeartRateVariabilityRmssdRecord::class) in granted) {
            try {
                var pageToken: String? = null
                do {
                    val resp = client.readRecords(
                        ReadRecordsRequest(
                            recordType = HeartRateVariabilityRmssdRecord::class,
                            timeRangeFilter = filter,
                            pageToken = pageToken,
                        )
                    )
                    for (r in resp.records) {
                        addRec(
                            r.time.toEpochMilli(),
                            "hrv_rmssd_ms",
                            r.heartRateVariabilityMillis,
                            r.metadata.dataOrigin.packageName,
                        )
                        latestHrv = r.heartRateVariabilityMillis
                        hrvCount++
                    }
                    pageToken = resp.pageToken
                } while (pageToken != null)
            } catch (_: Exception) {
            }
        }

        // 2. Oxygen Saturation (SpO2)
        if (HealthPermission.getReadPermission(OxygenSaturationRecord::class) in granted) {
            try {
                var pageToken: String? = null
                do {
                    val resp = client.readRecords(
                        ReadRecordsRequest(
                            recordType = OxygenSaturationRecord::class,
                            timeRangeFilter = filter,
                            pageToken = pageToken,
                        )
                    )
                    for (r in resp.records) {
                        addRec(
                            r.time.toEpochMilli(),
                            "spo2_pct",
                            r.percentage.value,
                            r.metadata.dataOrigin.packageName,
                        )
                        latestSpo2 = r.percentage.value
                        spo2Count++
                    }
                    pageToken = resp.pageToken
                } while (pageToken != null)
            } catch (_: Exception) {
            }
        }

        // 3. Respiratory Rate
        if (HealthPermission.getReadPermission(RespiratoryRateRecord::class) in granted) {
            try {
                var pageToken: String? = null
                do {
                    val resp = client.readRecords(
                        ReadRecordsRequest(
                            recordType = RespiratoryRateRecord::class,
                            timeRangeFilter = filter,
                            pageToken = pageToken,
                        )
                    )
                    for (r in resp.records) {
                        addRec(
                            r.time.toEpochMilli(),
                            "respiratory_rate",
                            r.rate,
                            r.metadata.dataOrigin.packageName,
                        )
                        latestBr = r.rate
                        brCount++
                    }
                    pageToken = resp.pageToken
                } while (pageToken != null)
            } catch (_: Exception) {
            }
        }

        // 4. Skin Temperature Delta
        if (HealthPermission.getReadPermission(SkinTemperatureRecord::class) in granted) {
            try {
                var pageToken: String? = null
                do {
                    val resp = client.readRecords(
                        ReadRecordsRequest(
                            recordType = SkinTemperatureRecord::class,
                            timeRangeFilter = filter,
                            pageToken = pageToken,
                        )
                    )
                    for (r in resp.records) {
                        val src = r.metadata.dataOrigin.packageName
                        for (d in r.deltas) {
                            val c = d.delta.inCelsius
                            addRec(d.time.toEpochMilli(), "skin_temp_delta_c", c, src)
                            latestTemp = c
                            tempCount++
                        }
                    }
                    pageToken = resp.pageToken
                } while (pageToken != null)
            } catch (_: Exception) {
            }
        }

        // 5. Resting Heart Rate
        if (HealthPermission.getReadPermission(RestingHeartRateRecord::class) in granted) {
            try {
                var pageToken: String? = null
                do {
                    val resp = client.readRecords(
                        ReadRecordsRequest(
                            recordType = RestingHeartRateRecord::class,
                            timeRangeFilter = filter,
                            pageToken = pageToken,
                        )
                    )
                    for (r in resp.records) {
                        addRec(
                            r.time.toEpochMilli(),
                            "resting_hr",
                            r.beatsPerMinute.toDouble(),
                            r.metadata.dataOrigin.packageName,
                        )
                        rhrCount++
                    }
                    pageToken = resp.pageToken
                } while (pageToken != null)
            } catch (_: Exception) {
            }
        }

        val payload = JSONObject().apply {
            put("device_model", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            put("records", recordsJson)
        }

        val endpoint = getEndpoint(ctx)
        val ok = postJson(endpoint, payload.toString())
        val nowMs = System.currentTimeMillis()
        val total = hrvCount + spo2Count + brCount + tempCount + rhrCount
        val summary = if (ok) {
            SyncSummary(
                ok = true,
                message = "Synced $total records (HRV:$hrvCount SpO2:$spo2Count BR:$brCount Temp:$tempCount RHR:$rhrCount)",
                hrvCount = hrvCount,
                spo2Count = spo2Count,
                brCount = brCount,
                tempCount = tempCount,
                rhrCount = rhrCount,
                latestHrv = latestHrv,
                latestSpo2 = latestSpo2,
                latestBr = latestBr,
                latestTemp = latestTemp,
                syncedAtMs = nowMs,
            )
        } else {
            SyncSummary(
                ok = false,
                message = "Upload failed to $endpoint (read $total local records)",
                hrvCount = hrvCount,
                spo2Count = spo2Count,
                brCount = brCount,
                tempCount = tempCount,
                rhrCount = rhrCount,
                latestHrv = latestHrv,
                latestSpo2 = latestSpo2,
                latestBr = latestBr,
                latestTemp = latestTemp,
                syncedAtMs = 0L,
            )
        }
        saveCached(ctx, summary)
        summary
    }

    private fun postJson(urlStr: String, body: String): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8000
                readTimeout = 12000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            conn.responseCode in 200..299
        } catch (_: Exception) {
            false
        } finally {
            conn?.disconnect()
        }
    }
}
