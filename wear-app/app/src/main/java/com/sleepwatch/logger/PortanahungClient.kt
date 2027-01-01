package com.sleepwatch.logger

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

data class AccountRowSummary(
    val key: String,
    val marketValue: Double,
    val dayChange: Double,
    val dayChangePct: Double
)

data class PortanahungSummary(
    val ok: Boolean,
    val totalMarketValue: Double,
    val totalCostBasis: Double,
    val totalGainLoss: Double,
    val totalGainLossPct: Double,
    val totalDayChange: Double,
    val totalDayChangePct: Double,
    val exPltrGainLoss: Double,
    val exPltrGainLossPct: Double,
    val pltrPrice: Double,
    val dbsExPltrDayChange: Double,
    val dbsExPltrDayChangePct: Double,
    val dbsExPltrGainLoss: Double,
    val dbsExPltrGainLossPct: Double,
    val accounts: List<AccountRowSummary>,
    val asOfLabel: String,
    val priceMode: String,
    val fetchedAtMs: Long,
    val syncFailed: Boolean = false
)

object PortanahungClient {
    private const val PREFS = "portanahung_prefs"
    private const val KEY_JSON = "cached_summary_json"
    private const val KEY_SHOW_BREAKDOWN = "show_breakdown_page"

    const val PORTFOLIOS_URL = "https://prtanahung.usdollar.win/api/portfolios"
    private val PORTFOLIO_ORDER = listOf("CUB", "PSC", "DBS", "FT")

    fun isShowBreakdown(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_SHOW_BREAKDOWN, false)

    fun setShowBreakdown(ctx: Context, showBreakdown: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_SHOW_BREAKDOWN, showBreakdown).apply()
    }

    fun getCached(ctx: Context): PortanahungSummary {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_JSON, null) ?: return emptySummary()
        return try {
            fromJson(JSONObject(raw))
        } catch (_: Exception) {
            emptySummary()
        }
    }

    private fun emptySummary() = PortanahungSummary(
        ok = false,
        totalMarketValue = 0.0,
        totalCostBasis = 0.0,
        totalGainLoss = 0.0,
        totalGainLossPct = 0.0,
        totalDayChange = 0.0,
        totalDayChangePct = 0.0,
        exPltrGainLoss = 0.0,
        exPltrGainLossPct = 0.0,
        pltrPrice = 0.0,
        dbsExPltrDayChange = 0.0,
        dbsExPltrDayChangePct = 0.0,
        dbsExPltrGainLoss = 0.0,
        dbsExPltrGainLossPct = 0.0,
        accounts = emptyList(),
        asOfLabel = "",
        priceMode = "",
        fetchedAtMs = 0L,
        syncFailed = false
    )

    private fun save(ctx: Context, s: PortanahungSummary) {
        val obj = JSONObject().apply {
            put("ok", s.ok)
            put("totalMarketValue", s.totalMarketValue)
            put("totalCostBasis", s.totalCostBasis)
            put("totalGainLoss", s.totalGainLoss)
            put("totalGainLossPct", s.totalGainLossPct)
            put("totalDayChange", s.totalDayChange)
            put("totalDayChangePct", s.totalDayChangePct)
            put("exPltrGainLoss", s.exPltrGainLoss)
            put("exPltrGainLossPct", s.exPltrGainLossPct)
            put("pltrPrice", s.pltrPrice)
            put("dbsExPltrDayChange", s.dbsExPltrDayChange)
            put("dbsExPltrDayChangePct", s.dbsExPltrDayChangePct)
            put("dbsExPltrGainLoss", s.dbsExPltrGainLoss)
            put("dbsExPltrGainLossPct", s.dbsExPltrGainLossPct)
            put("asOfLabel", s.asOfLabel)
            put("priceMode", s.priceMode)
            put("fetchedAtMs", s.fetchedAtMs)
            put("accounts", JSONArray().apply {
                for (a in s.accounts) {
                    put(JSONObject().apply {
                        put("key", a.key)
                        put("marketValue", a.marketValue)
                        put("dayChange", a.dayChange)
                        put("dayChangePct", a.dayChangePct)
                    })
                }
            })
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_JSON, obj.toString()).apply()
    }

    private fun fromJson(o: JSONObject): PortanahungSummary {
        val accs = mutableListOf<AccountRowSummary>()
        val arr = o.optJSONArray("accounts")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val a = arr.optJSONObject(i) ?: continue
                accs.add(
                    AccountRowSummary(
                        key = a.optString("key", ""),
                        marketValue = a.optDouble("marketValue", 0.0),
                        dayChange = a.optDouble("dayChange", 0.0),
                        dayChangePct = a.optDouble("dayChangePct", 0.0)
                    )
                )
            }
        }
        return PortanahungSummary(
            ok = o.optBoolean("ok", false),
            totalMarketValue = o.optDouble("totalMarketValue", 0.0),
            totalCostBasis = o.optDouble("totalCostBasis", 0.0),
            totalGainLoss = o.optDouble("totalGainLoss", 0.0),
            totalGainLossPct = o.optDouble("totalGainLossPct", 0.0),
            totalDayChange = o.optDouble("totalDayChange", 0.0),
            totalDayChangePct = o.optDouble("totalDayChangePct", 0.0),
            exPltrGainLoss = o.optDouble("exPltrGainLoss", 0.0),
            exPltrGainLossPct = o.optDouble("exPltrGainLossPct", 0.0),
            pltrPrice = o.optDouble("pltrPrice", 0.0),
            dbsExPltrDayChange = o.optDouble("dbsExPltrDayChange", 0.0),
            dbsExPltrDayChangePct = o.optDouble("dbsExPltrDayChangePct", 0.0),
            dbsExPltrGainLoss = o.optDouble("dbsExPltrGainLoss", 0.0),
            dbsExPltrGainLossPct = o.optDouble("dbsExPltrGainLossPct", 0.0),
            accounts = accs,
            asOfLabel = o.optString("asOfLabel", ""),
            priceMode = o.optString("priceMode", ""),
            fetchedAtMs = o.optLong("fetchedAtMs", 0L),
            syncFailed = false
        )
    }

    private data class HoldingItem(
        val symbol: String,
        val shares: Double,
        val cost: Double,
        val price: Double,
        val dayChangePct: Double
    )

    private data class CalcStats(
        val marketValue: Double,
        val costBasis: Double,
        val gainLoss: Double,
        val gainLossPct: Double,
        val dayChange: Double,
        val dayChangePct: Double
    )

    private fun calcStats(items: List<HoldingItem>): CalcStats {
        var mv = 0.0
        var cb = 0.0
        var dc = 0.0
        for (h in items) {
            if (h.shares <= 0.0 || h.price <= 0.0) continue
            val m = h.shares * h.price
            val denom = 1.0 + h.dayChangePct / 100.0
            val prev = if (denom != 0.0) h.price / denom else h.price
            mv += m
            cb += h.shares * h.cost
            dc += (h.price - prev) * h.shares
        }
        val gl = mv - cb
        val glPct = if (cb > 0.0) (gl / cb) * 100.0 else 0.0
        val dcBase = mv - dc
        val dcPct = if (dcBase > 0.0) (dc / dcBase) * 100.0 else 0.0
        return CalcStats(mv, cb, gl, glPct, dc, dcPct)
    }

    /**
     * Fetches live portfolio valuations directly from ropihung (https://prtanahung.usdollar.win/api/portfolios),
     * completely independent of phone or desktop browsers.
     */
    fun fetchAndCache(
        ctx: Context,
        connectTimeoutMs: Int = 4000,
        readTimeoutMs: Int = 8000
    ): PortanahungSummary {
        val conn = (URL(PORTFOLIOS_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("Accept", "application/json")
        }
        return try {
            if (conn.responseCode in 200..299) {
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val root = JSONObject(body)
                val ports = root.optJSONObject("portfolios") ?: return getCached(ctx).copy(syncFailed = true)

                val allHoldings = mutableListOf<HoldingItem>()
                val dbsHoldings = mutableListOf<HoldingItem>()
                val accountRows = mutableListOf<AccountRowSummary>()
                var pltrPrice = 0.0

                for (key in PORTFOLIO_ORDER) {
                    val arr = ports.optJSONArray(key) ?: JSONArray()
                    val list = mutableListOf<HoldingItem>()
                    for (i in 0 until arr.length()) {
                        val h = arr.optJSONObject(i) ?: continue
                        val sym = h.optString("symbol", "").trim().uppercase(Locale.US)
                        val sh = h.optDouble("shares", 0.0)
                        val cost = h.optDouble("cost", 0.0)
                        val price = if (h.isNull("price")) 0.0 else h.optDouble("price", 0.0)
                        val dc = if (h.isNull("dayChange")) 0.0 else h.optDouble("dayChange", 0.0)
                        if (sym == "PLTR" && price > 0.0) {
                            pltrPrice = price
                        }
                        if (sh > 0.0 && price > 0.0) {
                            val item = HoldingItem(sym, sh, cost, price, dc)
                            list.add(item)
                            allHoldings.add(item)
                            if (key == "DBS") dbsHoldings.add(item)
                        }
                    }
                    val st = calcStats(list)
                    accountRows.add(AccountRowSummary(key, st.marketValue, st.dayChange, st.dayChangePct))
                }

                val total = calcStats(allHoldings)
                val exPltr = calcStats(allHoldings.filter { it.symbol != "PLTR" })
                val dbsExPltr = calcStats(dbsHoldings.filter { it.symbol != "PLTR" })

                val retrievedAt = root.optString("retrievedAt", "")
                val asOfLabel = formatRetrievedTime(retrievedAt)
                val priceMode = root.optString("priceMode", "")

                val summary = PortanahungSummary(
                    ok = allHoldings.isNotEmpty(),
                    totalMarketValue = total.marketValue,
                    totalCostBasis = total.costBasis,
                    totalGainLoss = total.gainLoss,
                    totalGainLossPct = total.gainLossPct,
                    totalDayChange = total.dayChange,
                    totalDayChangePct = total.dayChangePct,
                    exPltrGainLoss = exPltr.gainLoss,
                    exPltrGainLossPct = exPltr.gainLossPct,
                    pltrPrice = pltrPrice,
                    dbsExPltrDayChange = dbsExPltr.dayChange,
                    dbsExPltrDayChangePct = dbsExPltr.dayChangePct,
                    dbsExPltrGainLoss = dbsExPltr.gainLoss,
                    dbsExPltrGainLossPct = dbsExPltr.gainLossPct,
                    accounts = accountRows,
                    asOfLabel = asOfLabel,
                    priceMode = priceMode,
                    fetchedAtMs = System.currentTimeMillis(),
                    syncFailed = false
                )
                save(ctx, summary)
                summary
            } else {
                getCached(ctx).copy(syncFailed = true)
            }
        } catch (_: Exception) {
            getCached(ctx).copy(syncFailed = true)
        } finally {
            conn.disconnect()
        }
    }

    private fun formatRetrievedTime(isoUtc: String): String {
        if (isoUtc.isBlank()) return ""
        return try {
            val cleaned = isoUtc.replace(Regex("\\.\\d+Z$"), "Z")
            val parser = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val date = parser.parse(cleaned) ?: return ""
            val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("Asia/Taipei")
            }
            fmt.format(date)
        } catch (_: Exception) {
            if (isoUtc.length >= 16) isoUtc.substring(5, 16).replace('T', ' ') else ""
        }
    }
}
