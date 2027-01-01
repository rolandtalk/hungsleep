package com.sleepwatch.logger

import android.graphics.Color
import android.text.format.DateFormat
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders
import androidx.wear.protolayout.DimensionBuilders
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import java.text.NumberFormat
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * 4th Wear OS Tile: Portanahung (https://prtanahung.usdollar.win on ropihung).
 * - Page 1 (Summary): PH red badge, Day Change hero, 2x2 Summary grid (Total Market Value,
 *   Total Cost Basis, Total G/L, G/L ex-PLTR), and independent crimson Refresh button.
 *   Tapping Total Market Value navigates to Page 2.
 * - Page 2 (Portfolio Breakdown): CUB / PSC / DBS / FT table + PLTR quote & DBS ex-PLTR metrics,
 *   with Back to Summary & Refresh buttons.
 */
class PortanahungTileService : TileService() {

    companion object {
        private const val RESOURCES_VERSION = "3"
        private const val CLICK_OPEN_BREAKDOWN = "ph_open_breakdown"
        private const val CLICK_BACK_SUMMARY = "ph_back_summary"
        private const val CLICK_FORCE_SYNC = "ph_force_sync"
        private const val CACHE_FRESH_MS = 60_000L

        private val fetchExecutor = Executors.newSingleThreadExecutor()

        private const val BG_NAVY = "#070B12"
        private const val CARD_BG = "#0F1622"
        private const val CARD_LINK_BG = "#D95309"
        private const val BORDER_LINE = "#243044"
        private const val BORDER_LINK = "#3B82F6"
        private const val PH_RED = "#E11D48"
        private const val REFRESH_RED = "#DC2626"
        private const val PILL_SLATE = "#162030"
        private const val TEXT_WHITE = "#F8FAFC"
        private const val TEXT_MUTED = "#8B9BB4"
        private const val TEXT_SUB = "#7A8CA5"
        private const val LINK_BLUE = "#60A5FA"
        private const val GREEN_POS = "#22C55E"
        private const val GREEN_SYNCED = "#4ADE80"
        private const val RED_NEG = "#FF5E6C"
    }

    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<TileBuilders.Tile> {
        val appCtx = applicationContext
        val clickedId = requestParams.currentState.lastClickableId

        val isPageToggle = when (clickedId) {
            CLICK_OPEN_BREAKDOWN -> {
                PortanahungClient.setShowBreakdown(appCtx, true)
                true
            }
            CLICK_BACK_SUMMARY -> {
                PortanahungClient.setShowBreakdown(appCtx, false)
                true
            }
            else -> false
        }

        val forceSync = clickedId == CLICK_FORCE_SYNC
        val showBreakdown = PortanahungClient.isShowBreakdown(appCtx)
        val cached = PortanahungClient.getCached(appCtx)
        val cacheFresh = cached.ok && (System.currentTimeMillis() - cached.fetchedAtMs) < CACHE_FRESH_MS

        // Instant page flip between Summary and Portfolio Breakdown when cache is fresh
        if (isPageToggle && cached.ok) {
            if (!cacheFresh) {
                fetchExecutor.execute { PortanahungClient.fetchAndCache(appCtx) }
            }
            return Futures.immediateFuture(buildTile(cached, showBreakdown, justSynced = false))
        }

        val future = SettableFuture.create<TileBuilders.Tile>()
        fetchExecutor.execute {
            try {
                val summary = if (forceSync || !cacheFresh) {
                    PortanahungClient.fetchAndCache(appCtx)
                } else {
                    cached
                }
                future.set(buildTile(summary, showBreakdown, justSynced = forceSync && !summary.syncFailed))
            } catch (_: Exception) {
                future.set(
                    buildTile(
                        PortanahungClient.getCached(appCtx).copy(syncFailed = true),
                        showBreakdown,
                        justSynced = false
                    )
                )
            }
        }
        return future
    }

    override fun onTileResourcesRequest(
        requestParams: RequestBuilders.ResourcesRequest
    ): ListenableFuture<ResourceBuilders.Resources> {
        return Futures.immediateFuture(
            ResourceBuilders.Resources.Builder()
                .setVersion(RESOURCES_VERSION)
                .build()
        )
    }

    private fun buildTile(s: PortanahungSummary, showBreakdown: Boolean, justSynced: Boolean): TileBuilders.Tile {
        val root = if (showBreakdown) {
            buildBreakdownPageRoot(s, justSynced)
        } else {
            buildSummaryPageRoot(s, justSynced)
        }

        val timeline = TimelineBuilders.Timeline.Builder()
            .addTimelineEntry(
                TimelineBuilders.TimelineEntry.Builder()
                    .setLayout(
                        LayoutElementBuilders.Layout.Builder()
                            .setRoot(root)
                            .build()
                    )
                    .build()
            )
            .build()

        return TileBuilders.Tile.Builder()
            .setResourcesVersion(RESOURCES_VERSION)
            .setFreshnessIntervalMillis(300_000L)
            .setTileTimeline(timeline)
            .build()
    }

    /**
     * Page 1: Summary UI matching the user's draft screenshot (PH red badge, Day Change hero,
     * 4 summary metrics where Total Market Value taps to open Page 2, and red Refresh pill).
     */
    private fun buildSummaryPageRoot(s: PortanahungSummary, justSynced: Boolean): LayoutElementBuilders.Box {
        val nf = NumberFormat.getNumberInstance(Locale.US)

        // Header: [PH] Summary · MM-dd HH:mm
        val headerRow = LayoutElementBuilders.Row.Builder()
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(buildPhBadge())
            .addContent(hSpacer(5f))
            .addContent(textEl("Summary", 11.5f, TEXT_WHITE, bold = true))
            .apply {
                if (s.asOfLabel.isNotEmpty()) {
                    addContent(hSpacer(5f))
                    addContent(textEl(s.asOfLabel, 8.2f, TEXT_MUTED, bold = false))
                }
            }
            .build()

        // Hero Day Change line right under header: -$41,117 (-0.83%)
        val dayColor = if (!s.ok) TEXT_WHITE else if (s.totalDayChange >= 0.0) GREEN_POS else RED_NEG
        val dayMoneyStr = if (s.ok) signedUsd(s.totalDayChange, nf) else "$--"
        val dayPctStr = if (s.ok) String.format(Locale.US, " (%s%.2f%%)", if (s.totalDayChangePct >= 0.0) "+" else "", s.totalDayChangePct) else ""

        val dayHeroRow = LayoutElementBuilders.Row.Builder()
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(textEl(dayMoneyStr, 17.5f, dayColor, bold = true))
            .addContent(textEl(dayPctStr, 11.2f, dayColor, bold = true))
            .build()

        // 2x2 Summary Card (186 x 104 dp — fits safely inside 228dp circle with zero corner clipping)
        val cellW = DimensionBuilders.dp(92f)
        val cellH = DimensionBuilders.dp(51f)

        val mvStr = if (s.ok) usd(s.totalMarketValue, nf) else "$--"
        val cbStr = if (s.ok) usd(s.totalCostBasis, nf) else "$--"
        val glStr = if (s.ok) signedUsd(s.totalGainLoss, nf) else "$--"
        val glColor = if (!s.ok) TEXT_WHITE else if (s.totalGainLoss >= 0.0) GREEN_POS else RED_NEG
        val glPctStr = if (s.ok) signedPct(s.totalGainLossPct) else "--%"

        val exStr = if (s.ok) signedUsd(s.exPltrGainLoss, nf) else "$--"
        val exColor = if (!s.ok) TEXT_WHITE else if (s.exPltrGainLoss >= 0.0) GREEN_POS else RED_NEG
        val exPctStr = if (s.ok) signedPct(s.exPltrGainLossPct) else "--%"

        // Top-left cell: Total Market Value -> orange tappable link to Page 2 (Portfolio Breakdown)
        val mvCell = metricCell(
            label = "MARKET VALUE ▸",
            labelColor = "#FFF7ED",
            value = mvStr,
            valueColor = TEXT_WHITE,
            sub = "CUB·PSC·DBS·FT",
            subColor = "#FED7AA",
            width = cellW,
            height = cellH,
            bgHex = CARD_LINK_BG,
            cellClickable = clickable(CLICK_OPEN_BREAKDOWN)
        )
        val cbCell = metricCell(
            label = "COST BASIS",
            labelColor = TEXT_MUTED,
            value = cbStr,
            valueColor = TEXT_WHITE,
            sub = "4 Portfolios",
            subColor = TEXT_SUB,
            width = cellW,
            height = cellH,
            bgHex = null,
            cellClickable = null
        )
        val glCell = metricCell(
            label = "TOTAL G/L",
            labelColor = TEXT_MUTED,
            value = glStr,
            valueColor = glColor,
            sub = glPctStr,
            subColor = glColor,
            width = cellW,
            height = cellH,
            bgHex = null,
            cellClickable = null
        )
        val exCell = metricCell(
            label = "G/L EX-PLTR",
            labelColor = TEXT_MUTED,
            value = exStr,
            valueColor = exColor,
            sub = exPctStr,
            subColor = exColor,
            width = cellW,
            height = cellH,
            bgHex = null,
            cellClickable = null
        )

        val vDiv = dividerBox(1f, 51f, BORDER_LINE)
        val hDiv = dividerBox(185f, 1f, BORDER_LINE)

        val gridCard = LayoutElementBuilders.Box.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(ColorBuilders.argb(Color.parseColor(CARD_BG)))
                            .setCorner(
                                ModifiersBuilders.Corner.Builder()
                                    .setRadius(DimensionBuilders.dp(14f))
                                    .build()
                            )
                            .build()
                    )
                    .setBorder(
                        ModifiersBuilders.Border.Builder()
                            .setWidth(DimensionBuilders.dp(1f))
                            .setColor(ColorBuilders.argb(Color.parseColor(BORDER_LINE)))
                            .build()
                    )
                    .build()
            )
            .addContent(
                LayoutElementBuilders.Column.Builder()
                    .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
                    .addContent(
                        LayoutElementBuilders.Row.Builder()
                            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                            .addContent(mvCell)
                            .addContent(vDiv)
                            .addContent(cbCell)
                            .build()
                    )
                    .addContent(hDiv)
                    .addContent(
                        LayoutElementBuilders.Row.Builder()
                            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                            .addContent(glCell)
                            .addContent(vDiv)
                            .addContent(exCell)
                            .build()
                    )
                    .build()
            )
            .build()

        val refreshPill = buildRefreshPill(s, justSynced, compact = false)

        val mainCol = LayoutElementBuilders.Column.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .addContent(headerRow)
            .addContent(vSpacer(3f))
            .addContent(dayHeroRow)
            .addContent(vSpacer(5f))
            .addContent(gridCard)
            .addContent(vSpacer(7f))
            .addContent(refreshPill)
            .build()

        return LayoutElementBuilders.Box.Builder()
            .setWidth(DimensionBuilders.expand())
            .setHeight(DimensionBuilders.expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(ColorBuilders.argb(Color.parseColor(BG_NAVY)))
                            .build()
                    )
                    .build()
            )
            .addContent(mainCol)
            .build()
    }

    /**
     * Page 2: Portfolio Summary breakdown (CUB / PSC / DBS / FT) + PLTR quote + DBS ex-PLTR metrics,
     * opened by tapping Total Market Value on Page 1.
     */
    private fun buildBreakdownPageRoot(s: PortanahungSummary, justSynced: Boolean): LayoutElementBuilders.Box {
        val nf = NumberFormat.getNumberInstance(Locale.US)

        val headerRow = LayoutElementBuilders.Row.Builder()
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(buildPhBadge())
            .addContent(hSpacer(5f))
            .addContent(textEl("Portfolios", 11.5f, TEXT_WHITE, bold = true))
            .build()

        // 4-row Account Table Card (174dp wide — zero corner clipping on round bezel)
        val tableCol = LayoutElementBuilders.Column.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)

        val rows = if (s.accounts.isNotEmpty()) {
            s.accounts
        } else {
            listOf("CUB", "PSC", "DBS", "FT").map { AccountRowSummary(it, 0.0, 0.0, 0.0) }
        }

        rows.forEachIndexed { idx, row ->
            val mvText = if (s.ok) usd(row.marketValue, nf) else "$--"
            val dcText = if (s.ok) signedUsd(row.dayChange, nf) else "$--"
            val dcColor = if (!s.ok) TEXT_WHITE else if (row.dayChange >= 0.0) GREEN_POS else RED_NEG

            val rowEl = LayoutElementBuilders.Row.Builder()
                .setWidth(DimensionBuilders.dp(170f))
                .setHeight(DimensionBuilders.dp(17.5f))
                .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                .addContent(
                    LayoutElementBuilders.Box.Builder()
                        .setWidth(DimensionBuilders.dp(34f))
                        .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_START)
                        .addContent(textEl(row.key, 9.8f, LINK_BLUE, bold = true))
                        .build()
                )
                .addContent(
                    LayoutElementBuilders.Box.Builder()
                        .setWidth(DimensionBuilders.dp(74f))
                        .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_END)
                        .addContent(textEl(mvText, 9.8f, TEXT_WHITE, bold = true))
                        .build()
                )
                .addContent(
                    LayoutElementBuilders.Box.Builder()
                        .setWidth(DimensionBuilders.dp(62f))
                        .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_END)
                        .addContent(textEl(dcText, 9.5f, dcColor, bold = true))
                        .build()
                )
                .build()

            tableCol.addContent(rowEl)
            if (idx < rows.lastIndex) {
                tableCol.addContent(dividerBox(166f, 0.8f, "#1C2738"))
            }
        }

        val tableCard = LayoutElementBuilders.Box.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(ColorBuilders.argb(Color.parseColor(CARD_BG)))
                            .setCorner(
                                ModifiersBuilders.Corner.Builder()
                                    .setRadius(DimensionBuilders.dp(12f))
                                    .build()
                            )
                            .build()
                    )
                    .setBorder(
                        ModifiersBuilders.Border.Builder()
                            .setWidth(DimensionBuilders.dp(1f))
                            .setColor(ColorBuilders.argb(Color.parseColor(BORDER_LINE)))
                            .build()
                    )
                    .setPadding(
                        ModifiersBuilders.Padding.Builder()
                            .setStart(DimensionBuilders.dp(6f))
                            .setEnd(DimensionBuilders.dp(6f))
                            .setTop(DimensionBuilders.dp(4f))
                            .setBottom(DimensionBuilders.dp(4f))
                            .build()
                    )
                    .build()
            )
            .addContent(tableCol.build())
            .build()

        // Additional Metrics Card: PLTR Quote + DBS ex-PLTR Day & Gain
        val pltrStr = if (s.ok && s.pltrPrice > 0.0) String.format(Locale.US, "$%.2f", s.pltrPrice) else "$--"
        val dbsDayStr = if (s.ok) "${signedUsd(s.dbsExPltrDayChange, nf)} (${signedPct(s.dbsExPltrDayChangePct)})" else "--"
        val dbsDayColor = if (!s.ok) TEXT_WHITE else if (s.dbsExPltrDayChange >= 0.0) GREEN_POS else RED_NEG
        val dbsGlStr = if (s.ok) "${signedUsd(s.dbsExPltrGainLoss, nf)} (${signedPct(s.dbsExPltrGainLossPct)})" else "--"
        val dbsGlColor = if (!s.ok) TEXT_WHITE else if (s.dbsExPltrGainLoss >= 0.0) GREEN_POS else RED_NEG

        val metricsCol = LayoutElementBuilders.Column.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .addContent(
                LayoutElementBuilders.Row.Builder()
                    .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                    .addContent(textEl("PLTR ", 7.8f, TEXT_MUTED, bold = false))
                    .addContent(textEl(pltrStr, 8.2f, TEXT_WHITE, bold = true))
                    .addContent(textEl(" · ex-P ", 7.6f, TEXT_MUTED, bold = false))
                    .addContent(textEl(dbsDayStr, 8.0f, dbsDayColor, bold = true))
                    .build()
            )
            .addContent(vSpacer(2.5f))
            .addContent(
                LayoutElementBuilders.Row.Builder()
                    .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                    .addContent(textEl("DBS ex-PLTR G/L ", 7.8f, TEXT_MUTED, bold = false))
                    .addContent(textEl(dbsGlStr, 8.4f, dbsGlColor, bold = true))
                    .build()
            )
            .build()

        val metricsCard = LayoutElementBuilders.Box.Builder()
            .setWidth(DimensionBuilders.dp(174f))
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(ColorBuilders.argb(Color.parseColor(CARD_BG)))
                            .setCorner(
                                ModifiersBuilders.Corner.Builder()
                                    .setRadius(DimensionBuilders.dp(10f))
                                    .build()
                            )
                            .build()
                    )
                    .setBorder(
                        ModifiersBuilders.Border.Builder()
                            .setWidth(DimensionBuilders.dp(1f))
                            .setColor(ColorBuilders.argb(Color.parseColor(BORDER_LINE)))
                            .build()
                    )
                    .setPadding(
                        ModifiersBuilders.Padding.Builder()
                            .setStart(DimensionBuilders.dp(6f))
                            .setEnd(DimensionBuilders.dp(6f))
                            .setTop(DimensionBuilders.dp(4f))
                            .setBottom(DimensionBuilders.dp(4f))
                            .build()
                    )
                    .build()
            )
            .addContent(metricsCol)
            .build()

        val backPill = LayoutElementBuilders.Box.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setClickable(clickable(CLICK_BACK_SUMMARY))
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(ColorBuilders.argb(Color.parseColor(PILL_SLATE)))
                            .setCorner(
                                ModifiersBuilders.Corner.Builder()
                                    .setRadius(DimensionBuilders.dp(12f))
                                    .build()
                            )
                            .build()
                    )
                    .setBorder(
                        ModifiersBuilders.Border.Builder()
                            .setWidth(DimensionBuilders.dp(1f))
                            .setColor(ColorBuilders.argb(Color.parseColor(BORDER_LINK)))
                            .build()
                    )
                    .setPadding(
                        ModifiersBuilders.Padding.Builder()
                            .setStart(DimensionBuilders.dp(9f))
                            .setEnd(DimensionBuilders.dp(9f))
                            .setTop(DimensionBuilders.dp(4f))
                            .setBottom(DimensionBuilders.dp(4f))
                            .build()
                    )
                    .build()
            )
            .addContent(textEl("◀ Summary", 8.8f, TEXT_WHITE, bold = true))
            .build()

        val refreshPill = buildRefreshPill(s, justSynced, compact = true)

        val bottomRow = LayoutElementBuilders.Row.Builder()
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(backPill)
            .addContent(hSpacer(6f))
            .addContent(refreshPill)
            .build()

        val mainCol = LayoutElementBuilders.Column.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .addContent(headerRow)
            .addContent(vSpacer(5f))
            .addContent(tableCard)
            .addContent(vSpacer(5f))
            .addContent(metricsCard)
            .addContent(vSpacer(6f))
            .addContent(bottomRow)
            .build()

        return LayoutElementBuilders.Box.Builder()
            .setWidth(DimensionBuilders.expand())
            .setHeight(DimensionBuilders.expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(ColorBuilders.argb(Color.parseColor(BG_NAVY)))
                            .build()
                    )
                    .build()
            )
            .addContent(mainCol)
            .build()
    }

    private fun buildPhBadge(): LayoutElementBuilders.Box =
        LayoutElementBuilders.Box.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(ColorBuilders.argb(Color.parseColor(PH_RED)))
                            .setCorner(
                                ModifiersBuilders.Corner.Builder()
                                    .setRadius(DimensionBuilders.dp(5f))
                                    .build()
                            )
                            .build()
                    )
                    .setPadding(
                        ModifiersBuilders.Padding.Builder()
                            .setStart(DimensionBuilders.dp(5f))
                            .setEnd(DimensionBuilders.dp(5f))
                            .setTop(DimensionBuilders.dp(1.5f))
                            .setBottom(DimensionBuilders.dp(1.5f))
                            .build()
                    )
                    .build()
            )
            .addContent(textEl("PH", 9.0f, TEXT_WHITE, bold = true))
            .build()

    private fun buildRefreshPill(
        s: PortanahungSummary,
        justSynced: Boolean,
        compact: Boolean
    ): LayoutElementBuilders.Box {
        val timeStr = if (s.fetchedAtMs > 0L) {
            DateFormat.format("HH:mm:ss", s.fetchedAtMs).toString()
        } else {
            ""
        }
        val label = when {
            s.syncFailed -> "↻ Retry"
            justSynced && timeStr.isNotEmpty() -> if (compact) "✓ $timeStr" else "✓ Synced $timeStr"
            compact -> "↻ Sync"
            else -> "↻ Refresh"
        }
        val bgHex = when {
            s.syncFailed -> "#450A0A"
            justSynced -> "#0F2E1D"
            else -> REFRESH_RED
        }
        val borderHex = when {
            s.syncFailed -> RED_NEG
            justSynced -> GREEN_SYNCED
            else -> "#FB7185"
        }
        val textHex = when {
            justSynced -> GREEN_SYNCED
            else -> TEXT_WHITE
        }

        return LayoutElementBuilders.Box.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setClickable(clickable(CLICK_FORCE_SYNC))
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(ColorBuilders.argb(Color.parseColor(bgHex)))
                            .setCorner(
                                ModifiersBuilders.Corner.Builder()
                                    .setRadius(DimensionBuilders.dp(12f))
                                    .build()
                            )
                            .build()
                    )
                    .setBorder(
                        ModifiersBuilders.Border.Builder()
                            .setWidth(DimensionBuilders.dp(1f))
                            .setColor(ColorBuilders.argb(Color.parseColor(borderHex)))
                            .build()
                    )
                    .setPadding(
                        ModifiersBuilders.Padding.Builder()
                            .setStart(DimensionBuilders.dp(if (compact) 10f else 14f))
                            .setEnd(DimensionBuilders.dp(if (compact) 10f else 14f))
                            .setTop(DimensionBuilders.dp(4f))
                            .setBottom(DimensionBuilders.dp(4f))
                            .build()
                    )
                    .build()
            )
            .addContent(textEl(label, 8.8f, textHex, bold = true))
            .build()
    }

    private fun metricCell(
        label: String,
        labelColor: String,
        value: String,
        valueColor: String,
        sub: String,
        subColor: String,
        width: DimensionBuilders.DpProp,
        height: DimensionBuilders.DpProp,
        bgHex: String?,
        cellClickable: ModifiersBuilders.Clickable?
    ): LayoutElementBuilders.Box {
        val valueSp = when {
            value.length >= 11 -> 10.6f
            value.length >= 10 -> 11.4f
            else -> 12.0f
        }
        val col = LayoutElementBuilders.Column.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_START)
            .addContent(textEl(label, 7.6f, labelColor, bold = cellClickable != null))
            .addContent(vSpacer(2f))
            .addContent(textEl(value, valueSp, valueColor, bold = true))
            .addContent(vSpacer(2f))
            .addContent(textEl(sub, 7.6f, subColor, bold = false))
            .build()

        val modBuilder = ModifiersBuilders.Modifiers.Builder()
            .setPadding(
                ModifiersBuilders.Padding.Builder()
                    .setStart(DimensionBuilders.dp(8f))
                    .setEnd(DimensionBuilders.dp(4f))
                    .setTop(DimensionBuilders.dp(3f))
                    .setBottom(DimensionBuilders.dp(3f))
                    .build()
            )
        if (bgHex != null) {
            modBuilder.setBackground(
                ModifiersBuilders.Background.Builder()
                    .setColor(ColorBuilders.argb(Color.parseColor(bgHex)))
                    .setCorner(
                        ModifiersBuilders.Corner.Builder()
                            .setRadius(DimensionBuilders.dp(12f))
                            .build()
                    )
                    .build()
            )
        }
        if (cellClickable != null) {
            modBuilder.setClickable(cellClickable)
        }

        return LayoutElementBuilders.Box.Builder()
            .setWidth(width)
            .setHeight(height)
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_START)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(modBuilder.build())
            .addContent(col)
            .build()
    }

    private fun dividerBox(wDp: Float, hDp: Float, hexColor: String): LayoutElementBuilders.Box =
        LayoutElementBuilders.Box.Builder()
            .setWidth(DimensionBuilders.dp(wDp))
            .setHeight(DimensionBuilders.dp(hDp))
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(ColorBuilders.argb(Color.parseColor(hexColor)))
                            .build()
                    )
                    .build()
            )
            .build()

    private fun clickable(id: String): ModifiersBuilders.Clickable =
        ModifiersBuilders.Clickable.Builder()
            .setId(id)
            .setOnClick(ActionBuilders.LoadAction.Builder().build())
            .build()

    private fun usd(amount: Double, nf: NumberFormat): String =
        "$${nf.format(abs(amount).roundToLong())}"

    private fun signedUsd(amount: Double, nf: NumberFormat): String {
        val sign = if (amount >= 0.0) "+" else "-"
        return "${sign}$${nf.format(abs(amount).roundToLong())}"
    }

    private fun signedPct(pct: Double): String =
        String.format(Locale.US, "%s%.2f%%", if (pct >= 0.0) "+" else "", pct)

    private fun textEl(value: String, sp: Float, hexColor: String, bold: Boolean): LayoutElementBuilders.Text {
        val style = LayoutElementBuilders.FontStyle.Builder()
            .setSize(DimensionBuilders.sp(sp))
            .setColor(ColorBuilders.argb(Color.parseColor(hexColor)))
            .setWeight(
                if (bold) LayoutElementBuilders.FONT_WEIGHT_BOLD
                else LayoutElementBuilders.FONT_WEIGHT_NORMAL
            )
            .build()
        return LayoutElementBuilders.Text.Builder()
            .setText(value)
            .setMaxLines(1)
            .setOverflow(LayoutElementBuilders.TEXT_OVERFLOW_ELLIPSIZE)
            .setFontStyle(style)
            .build()
    }

    private fun vSpacer(dp: Float): LayoutElementBuilders.Spacer =
        LayoutElementBuilders.Spacer.Builder()
            .setHeight(DimensionBuilders.dp(dp))
            .build()

    private fun hSpacer(dp: Float): LayoutElementBuilders.Spacer =
        LayoutElementBuilders.Spacer.Builder()
            .setWidth(DimensionBuilders.dp(dp))
            .build()
}
