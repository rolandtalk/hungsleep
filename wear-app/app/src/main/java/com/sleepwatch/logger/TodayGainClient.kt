package com.sleepwatch.logger

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class TodayGainSummary(
    val ok: Boolean,
    val holdingsCount: Int,
    val marketValue: Long,
    val cost: Long,
    val unrealizedGain: Long,
    val returnPct: Double,
    val todayGain: Long,
    val asOf: String,
    val priorDate: String,
    val fetchedAtMs: Long = 0L
)

object TodayGainClient {
    private const val PREFS = "todaygain_prefs"
    private const val KEY_OK = "ok"
    private const val KEY_HOLDINGS = "holdings_count"
    private const val KEY_MARKET = "market_value"
    private const val KEY_COST = "cost"
    private const val KEY_GAIN = "unrealized_gain"
    private const val KEY_RETURN_PCT = "return_pct"
    private const val KEY_TODAY = "today_gain"
    private const val KEY_AS_OF = "as_of"
    private const val KEY_PRIOR_DATE = "prior_date"
    private const val KEY_FETCHED_AT = "fetched_at_ms"
    private const val KEY_SHOW_FULL_LOWER = "show_full_lower"

    const val SUMMARY_URL = "https://todaygain.usdollar.win/api/summary"

    fun isShowFullLower(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_SHOW_FULL_LOWER, false)

    fun setShowFullLower(ctx: Context, fullLower: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_SHOW_FULL_LOWER, fullLower).apply()
    }

    fun getCached(ctx: Context): TodayGainSummary {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return TodayGainSummary(
            ok = p.getBoolean(KEY_OK, false),
            holdingsCount = p.getInt(KEY_HOLDINGS, 0),
            marketValue = p.getLong(KEY_MARKET, 0L),
            cost = p.getLong(KEY_COST, 0L),
            unrealizedGain = p.getLong(KEY_GAIN, 0L),
            returnPct = p.getFloat(KEY_RETURN_PCT, 0f).toDouble(),
            todayGain = p.getLong(KEY_TODAY, 0L),
            asOf = p.getString(KEY_AS_OF, "") ?: "",
            priorDate = p.getString(KEY_PRIOR_DATE, "") ?: "",
            fetchedAtMs = p.getLong(KEY_FETCHED_AT, 0L)
        )
    }

    private fun save(ctx: Context, s: TodayGainSummary) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            putBoolean(KEY_OK, s.ok)
            putInt(KEY_HOLDINGS, s.holdingsCount)
            putLong(KEY_MARKET, s.marketValue)
            putLong(KEY_COST, s.cost)
            putLong(KEY_GAIN, s.unrealizedGain)
            putFloat(KEY_RETURN_PCT, s.returnPct.toFloat())
            putLong(KEY_TODAY, s.todayGain)
            putString(KEY_AS_OF, s.asOf)
            putString(KEY_PRIOR_DATE, s.priorDate)
            putLong(KEY_FETCHED_AT, s.fetchedAtMs)
            apply()
        }
    }

    fun fetchAndCache(ctx: Context, connectTimeoutMs: Int = 3500, readTimeoutMs: Int = 4500): TodayGainSummary {
        val conn = (URL(SUMMARY_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("Accept", "application/json")
        }
        return try {
            if (conn.responseCode in 200..299) {
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val json = JSONObject(body)
                if (json.optBoolean("ok", false)) {
                    val summary = TodayGainSummary(
                        ok = true,
                        holdingsCount = json.optInt("holdings_count", 0),
                        marketValue = json.optLong("market_value", 0L),
                        cost = json.optLong("cost", 0L),
                        unrealizedGain = json.optLong("unrealized_gain", 0L),
                        returnPct = json.optDouble("return_pct", 0.0),
                        todayGain = json.optLong("today_gain", 0L),
                        asOf = json.optString("as_of", ""),
                        priorDate = if (json.isNull("prior_date")) "" else json.optString("prior_date", ""),
                        fetchedAtMs = System.currentTimeMillis()
                    )
                    save(ctx, summary)
                    summary
                } else {
                    getCached(ctx)
                }
            } else {
                getCached(ctx)
            }
        } catch (_: Exception) {
            getCached(ctx)
        } finally {
            conn.disconnect()
        }
    }
}
