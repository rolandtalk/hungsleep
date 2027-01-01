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

class TodayGainTileService : TileService() {

    companion object {
        private const val RESOURCES_VERSION = "3"
        private const val CLICK_SHOW_FULL_LOWER = "tg_show_full_lower"
        private const val CLICK_SHOW_TODAY_TOP = "tg_show_today_top"
        private const val CLICK_FORCE_SYNC = "tg_force_sync"
        private const val CACHE_FRESH_MS = 60_000L

        private val fetchExecutor = Executors.newSingleThreadExecutor()

        private const val BG_DARK = "#050C08"
        private const val CARD_BG = "#0A1711"
        private const val CARD_BG_RECESSED = "#07120D"
        private const val HERO_BG = "#0E2419"
        private const val HERO_SHADOW_RING = "#040A07"
        private const val BORDER_LINE = "#1E382B"
        private const val BORDER_RECESSED = "#172B21"
        private const val HERO_BORDER_POS = "#6CC653"
        private const val HERO_BORDER_NEG = "#D95766"
        private const val BADGE_BG = "#0D2016"
        private const val BADGE_BORDER = "#69B550"
        private const val PILL_BG = "#122B1E"
        private const val SYNC_PILL_BG = "#163826"
        private const val TEXT_WHITE = "#F3FAF6"
        private const val TEXT_RECESSED = "#A6BEB2"
        private const val TEXT_MUTED = "#8AA69A"
        private const val TEXT_SUB = "#769386"
        private const val LIME_POS = "#A6F06C"
        private const val GREEN_SYNCED = "#4ADE80"
        private const val CORAL_NEG = "#FF6B7A"
    }

    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<TileBuilders.Tile> {
        val appCtx = applicationContext
        val clickedId = requestParams.currentState.lastClickableId

        val isLayerToggle = when (clickedId) {
            CLICK_SHOW_FULL_LOWER -> {
                TodayGainClient.setShowFullLower(appCtx, true)
                true
            }
            CLICK_SHOW_TODAY_TOP -> {
                TodayGainClient.setShowFullLower(appCtx, false)
                true
            }
            else -> false
        }

        val forceSync = clickedId == CLICK_FORCE_SYNC
        val showFullLower = TodayGainClient.isShowFullLower(appCtx)
        val cached = TodayGainClient.getCached(appCtx)
        val cacheFresh = cached.ok && (System.currentTimeMillis() - cached.fetchedAtMs) < CACHE_FRESH_MS

        // Instant UI response when toggling between the two layers with fresh cached data
        if (isLayerToggle && cached.ok) {
            if (!cacheFresh) {
                fetchExecutor.execute { TodayGainClient.fetchAndCache(appCtx, forceRefresh = false) }
            }
            return Futures.immediateFuture(buildTile(cached, showFullLower, justSynced = false))
        }

        val future = SettableFuture.create<TileBuilders.Tile>()
        fetchExecutor.execute {
            try {
                val summary = if (forceSync || !cacheFresh) {
                    TodayGainClient.fetchAndCache(appCtx, forceRefresh = forceSync)
                } else {
                    cached
                }
                future.set(buildTile(summary, showFullLower, justSynced = forceSync && !summary.syncFailed))
            } catch (_: Exception) {
                future.set(
                    buildTile(
                        TodayGainClient.getCached(appCtx).copy(syncFailed = true),
                        showFullLower,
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

    private fun buildTile(s: TodayGainSummary, showFullLower: Boolean, justSynced: Boolean): TileBuilders.Tile {
        val root = if (showFullLower) {
            buildFullLowerExposedRoot(s, justSynced)
        } else {
            buildLayeredTodayOnTopRoot(s, justSynced)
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
     * Default state: Two overlapping layers + independent real-time YFinance Sync button.
     * - Lower layer: full 2x2 portfolio card, with the top row (台股市值 & 台股成本) exposed & tappable.
     * - Upper layer: enlarged 今日盈虧 hero card floating over the lower half.
     * - Bottom pill button: triggers live server-side YFinance/TWSE price sync (?refresh=1).
     */
    private fun buildLayeredTodayOnTopRoot(s: TodayGainSummary, justSynced: Boolean): LayoutElementBuilders.Box {
        val nf = NumberFormat.getNumberInstance(Locale.US)
        val header = buildHeaderRow(clickable(CLICK_FORCE_SYNC))
        val lowerGrid = buildGridCard(
            s = s,
            nf = nf,
            recessed = true,
            cardClickable = clickable(CLICK_SHOW_FULL_LOWER),
            todayCellClickable = null
        )

        // Layer 1 (Lower): sits at top-center, top row fully visible above the floating hero card
        val lowerLayer = LayoutElementBuilders.Column.Builder()
            .setWidth(DimensionBuilders.expand())
            .setHeight(DimensionBuilders.expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .addContent(vSpacer(16f))
            .addContent(header)
            .addContent(vSpacer(5f))
            .addContent(lowerGrid)
            .build()

        // Layer 2 (Upper): enlarged 今日盈虧 card floating over the lower half of the 2x2 card
        val todayStr = if (s.ok) signedMoney(s.todayGain, nf) else "NT$--"
        val isPos = !s.ok || s.todayGain >= 0L
        val todayColor = if (!s.ok) TEXT_WHITE else if (isPos) LIME_POS else CORAL_NEG
        val heroBorderColor = if (isPos) HERO_BORDER_POS else HERO_BORDER_NEG
        val priorShort = formatShortDate(s.priorDate)
        val todayNoteStr = if (priorShort.isNotEmpty()) "相對 $priorShort 收盤" else "相對昨日收盤"
        val timeTag = if (s.ok && s.asOf.isNotEmpty()) formatShortAsOf(s.asOf) else "--"

        val heroValueSp = when {
            todayStr.length >= 13 -> 17.0f
            todayStr.length >= 12 -> 18.5f
            todayStr.length >= 11 -> 20.0f
            else -> 22.0f
        }

        val heroTopRow = LayoutElementBuilders.Row.Builder()
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(textEl("今日盈虧", 12.2f, "#CFE6D9", bold = true))
            .addContent(hSpacer(7f))
            .addContent(textEl(timeTag, 8.8f, "#7FA592", bold = false))
            .build()

        val heroInner = LayoutElementBuilders.Column.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .addContent(heroTopRow)
            .addContent(vSpacer(2.5f))
            .addContent(textEl(todayStr, heroValueSp, todayColor, bold = true))
            .addContent(vSpacer(2.5f))
            .addContent(textEl(todayNoteStr, 10.2f, "#9BB8A8", bold = false))
            .build()

        val heroCard = LayoutElementBuilders.Box.Builder()
            .setWidth(DimensionBuilders.dp(174f))
            .setHeight(DimensionBuilders.dp(82f))
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setClickable(clickable(CLICK_FORCE_SYNC))
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(ColorBuilders.argb(Color.parseColor(HERO_BG)))
                            .setCorner(
                                ModifiersBuilders.Corner.Builder()
                                    .setRadius(DimensionBuilders.dp(15f))
                                    .build()
                            )
                            .build()
                    )
                    .setBorder(
                        ModifiersBuilders.Border.Builder()
                            .setWidth(DimensionBuilders.dp(1.6f))
                            .setColor(ColorBuilders.argb(Color.parseColor(heroBorderColor)))
                            .build()
                    )
                    .setPadding(
                        ModifiersBuilders.Padding.Builder()
                            .setStart(DimensionBuilders.dp(8f))
                            .setEnd(DimensionBuilders.dp(8f))
                            .setTop(DimensionBuilders.dp(5f))
                            .setBottom(DimensionBuilders.dp(5f))
                            .build()
                    )
                    .build()
            )
            .addContent(heroInner)
            .build()

        val heroElevatedWrap = LayoutElementBuilders.Box.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(ColorBuilders.argb(Color.parseColor(HERO_SHADOW_RING)))
                            .setCorner(
                                ModifiersBuilders.Corner.Builder()
                                    .setRadius(DimensionBuilders.dp(18f))
                                    .build()
                            )
                            .build()
                    )
                    .setPadding(
                        ModifiersBuilders.Padding.Builder()
                            .setAll(DimensionBuilders.dp(3f))
                            .build()
                    )
                    .build()
            )
            .addContent(heroCard)
            .build()

        val syncPill = buildSyncButtonPill(s, justSynced, compact = false)

        // Non-clickable top spacer allows taps on the exposed upper part of Layer 1 to pass through
        val upperLayer = LayoutElementBuilders.Column.Builder()
            .setWidth(DimensionBuilders.expand())
            .setHeight(DimensionBuilders.expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .addContent(vSpacer(92f))
            .addContent(heroElevatedWrap)
            .addContent(vSpacer(6f))
            .addContent(syncPill)
            .build()

        return LayoutElementBuilders.Box.Builder()
            .setWidth(DimensionBuilders.expand())
            .setHeight(DimensionBuilders.expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_TOP)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(ColorBuilders.argb(Color.parseColor(BG_DARK)))
                            .build()
                    )
                    .build()
            )
            .addContent(lowerLayer)
            .addContent(upperLayer)
            .build()
    }

    /**
     * Expanded state: The entire lower 2x2 portfolio layer is fully exposed,
     * with side-by-side pills to return to enlarged 今日盈虧 or sync live YFinance prices.
     */
    private fun buildFullLowerExposedRoot(s: TodayGainSummary, justSynced: Boolean): LayoutElementBuilders.Box {
        val nf = NumberFormat.getNumberInstance(Locale.US)
        val header = buildHeaderRow(clickable(CLICK_FORCE_SYNC))
        val fullGrid = buildGridCard(
            s = s,
            nf = nf,
            recessed = false,
            cardClickable = clickable(CLICK_FORCE_SYNC),
            todayCellClickable = clickable(CLICK_SHOW_TODAY_TOP)
        )

        val backToTodayPill = LayoutElementBuilders.Box.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setClickable(clickable(CLICK_SHOW_TODAY_TOP))
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(ColorBuilders.argb(Color.parseColor(PILL_BG)))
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
                            .setStart(DimensionBuilders.dp(9f))
                            .setEnd(DimensionBuilders.dp(9f))
                            .setTop(DimensionBuilders.dp(4f))
                            .setBottom(DimensionBuilders.dp(4f))
                            .build()
                    )
                    .build()
            )
            .addContent(textEl("▲ 今日盈虧", 8.8f, TEXT_WHITE, bold = true))
            .build()

        val syncPill = buildSyncButtonPill(s, justSynced, compact = true)

        val bottomRow = LayoutElementBuilders.Row.Builder()
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(backToTodayPill)
            .addContent(hSpacer(6f))
            .addContent(syncPill)
            .build()

        val mainCol = LayoutElementBuilders.Column.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .addContent(header)
            .addContent(vSpacer(6f))
            .addContent(fullGrid)
            .addContent(vSpacer(7f))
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
                            .setColor(ColorBuilders.argb(Color.parseColor(BG_DARK)))
                            .build()
                    )
                    .build()
            )
            .addContent(mainCol)
            .build()
    }

    private fun buildSyncButtonPill(
        s: TodayGainSummary,
        justSynced: Boolean,
        compact: Boolean
    ): LayoutElementBuilders.Box {
        val syncTime = s.syncedAt.ifEmpty {
            if (s.fetchedAtMs > 0L) DateFormat.format("HH:mm:ss", s.fetchedAtMs).toString() else ""
        }
        val srcTag = if (s.priceSource.equals("twse_mis", ignoreCase = true)) "TWSE" else "YF"

        val label = when {
            s.syncFailed -> "↻ 重試同步"
            justSynced && syncTime.isNotEmpty() -> if (compact) "✓ $syncTime" else "✓ $srcTag $syncTime"
            compact -> "↻ 即時價"
            else -> "↻ 同步即時價 (YF)"
        }
        val textColor = when {
            s.syncFailed -> CORAL_NEG
            justSynced -> GREEN_SYNCED
            else -> LIME_POS
        }
        val borderColor = when {
            s.syncFailed -> HERO_BORDER_NEG
            justSynced -> GREEN_SYNCED
            else -> BADGE_BORDER
        }

        return LayoutElementBuilders.Box.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setClickable(clickable(CLICK_FORCE_SYNC))
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(ColorBuilders.argb(Color.parseColor(SYNC_PILL_BG)))
                            .setCorner(
                                ModifiersBuilders.Corner.Builder()
                                    .setRadius(DimensionBuilders.dp(12f))
                                    .build()
                            )
                            .build()
                    )
                    .setBorder(
                        ModifiersBuilders.Border.Builder()
                            .setWidth(DimensionBuilders.dp(1.1f))
                            .setColor(ColorBuilders.argb(Color.parseColor(borderColor)))
                            .build()
                    )
                    .setPadding(
                        ModifiersBuilders.Padding.Builder()
                            .setStart(DimensionBuilders.dp(if (compact) 9f else 12f))
                            .setEnd(DimensionBuilders.dp(if (compact) 9f else 12f))
                            .setTop(DimensionBuilders.dp(4f))
                            .setBottom(DimensionBuilders.dp(4f))
                            .build()
                    )
                    .build()
            )
            .addContent(textEl(label, 8.8f, textColor, bold = true))
            .build()
    }

    private fun buildHeaderRow(clickable: ModifiersBuilders.Clickable): LayoutElementBuilders.Box {
        val tgBadge = LayoutElementBuilders.Box.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(ColorBuilders.argb(Color.parseColor(BADGE_BG)))
                            .setCorner(
                                ModifiersBuilders.Corner.Builder()
                                    .setRadius(DimensionBuilders.dp(6f))
                                    .build()
                            )
                            .build()
                    )
                    .setBorder(
                        ModifiersBuilders.Border.Builder()
                            .setWidth(DimensionBuilders.dp(1f))
                            .setColor(ColorBuilders.argb(Color.parseColor(BADGE_BORDER)))
                            .build()
                    )
                    .setPadding(
                        ModifiersBuilders.Padding.Builder()
                            .setStart(DimensionBuilders.dp(5f))
                            .setEnd(DimensionBuilders.dp(5f))
                            .setTop(DimensionBuilders.dp(2f))
                            .setBottom(DimensionBuilders.dp(2f))
                            .build()
                    )
                    .build()
            )
            .addContent(textEl("TG", 9.0f, LIME_POS, bold = true))
            .build()

        val row = LayoutElementBuilders.Row.Builder()
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(tgBadge)
            .addContent(hSpacer(5f))
            .addContent(textEl("今天賺多少", 12.0f, TEXT_WHITE, bold = true))
            .build()

        return LayoutElementBuilders.Box.Builder()
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setClickable(clickable)
                    .build()
            )
            .addContent(row)
            .build()
    }

    private fun buildGridCard(
        s: TodayGainSummary,
        nf: NumberFormat,
        recessed: Boolean,
        cardClickable: ModifiersBuilders.Clickable?,
        todayCellClickable: ModifiersBuilders.Clickable?
    ): LayoutElementBuilders.Box {
        val valueNeutral = if (recessed) TEXT_RECESSED else TEXT_WHITE
        val bgHex = if (recessed) CARD_BG_RECESSED else CARD_BG
        val borderHex = if (recessed) BORDER_RECESSED else BORDER_LINE

        val marketStr = if (s.ok) "NT$${nf.format(s.marketValue)}" else "NT$--"
        val holdingsStr = if (s.ok) "${s.holdingsCount} 檔持股" else "點擊重整"
        val costStr = if (s.ok) "NT$${nf.format(s.cost)}" else "NT$--"

        val gainStr = if (s.ok) signedMoney(s.unrealizedGain, nf) else "NT$--"
        val gainColor = if (!s.ok) valueNeutral else if (s.unrealizedGain >= 0L) LIME_POS else CORAL_NEG
        val retSign = if (s.returnPct >= 0.0) "+" else ""
        val retStr = if (s.ok) String.format(Locale.US, "%s%.2f%%", retSign, s.returnPct) else "--%"

        val todayStr = if (s.ok) signedMoney(s.todayGain, nf) else "NT$--"
        val todayColor = if (!s.ok) valueNeutral else if (s.todayGain >= 0L) LIME_POS else CORAL_NEG
        val priorShort = formatShortDate(s.priorDate)
        val todayNoteStr = if (priorShort.isNotEmpty()) "相對 $priorShort 收盤" else "相對昨日收盤"

        val cellWidth = DimensionBuilders.dp(92f)
        val cellHeight = DimensionBuilders.dp(54f)

        val topLeft = metricCell("台股市值", marketStr, valueNeutral, holdingsStr, cellWidth, cellHeight, null)
        val topRight = metricCell("台股成本", costStr, valueNeutral, "依券商畫面成本", cellWidth, cellHeight, null)
        val botLeft = metricCell("未實現損益", gainStr, gainColor, retStr, cellWidth, cellHeight, null)
        val botRight = metricCell("本日盈虧", todayStr, todayColor, todayNoteStr, cellWidth, cellHeight, todayCellClickable)

        val vDivider = LayoutElementBuilders.Box.Builder()
            .setWidth(DimensionBuilders.dp(1f))
            .setHeight(cellHeight)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(ColorBuilders.argb(Color.parseColor(borderHex)))
                            .build()
                    )
                    .build()
            )
            .build()

        val hDivider = LayoutElementBuilders.Box.Builder()
            .setWidth(DimensionBuilders.dp(185f))
            .setHeight(DimensionBuilders.dp(1f))
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(ColorBuilders.argb(Color.parseColor(borderHex)))
                            .build()
                    )
                    .build()
            )
            .build()

        val rowTop = LayoutElementBuilders.Row.Builder()
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(topLeft)
            .addContent(vDivider)
            .addContent(topRight)
            .build()

        val rowBottom = LayoutElementBuilders.Row.Builder()
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(botLeft)
            .addContent(vDivider)
            .addContent(botRight)
            .build()

        val modBuilder = ModifiersBuilders.Modifiers.Builder()
            .setBackground(
                ModifiersBuilders.Background.Builder()
                    .setColor(ColorBuilders.argb(Color.parseColor(bgHex)))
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
                    .setColor(ColorBuilders.argb(Color.parseColor(borderHex)))
                    .build()
            )
        if (cardClickable != null) {
            modBuilder.setClickable(cardClickable)
        }

        return LayoutElementBuilders.Box.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(modBuilder.build())
            .addContent(
                LayoutElementBuilders.Column.Builder()
                    .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
                    .addContent(rowTop)
                    .addContent(hDivider)
                    .addContent(rowBottom)
                    .build()
            )
            .build()
    }

    private fun metricCell(
        label: String,
        value: String,
        valueColor: String,
        sub: String,
        width: DimensionBuilders.DpProp,
        height: DimensionBuilders.DpProp,
        cellClickable: ModifiersBuilders.Clickable?
    ): LayoutElementBuilders.Box {
        val valueSp = when {
            value.length >= 13 -> 9.8f
            value.length >= 12 -> 10.6f
            else -> 11.4f
        }
        val col = LayoutElementBuilders.Column.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_START)
            .addContent(textEl(label, 8.2f, TEXT_MUTED, bold = false))
            .addContent(vSpacer(2.5f))
            .addContent(textEl(value, valueSp, valueColor, bold = true))
            .addContent(vSpacer(2.5f))
            .addContent(textEl(sub, 7.6f, TEXT_SUB, bold = false))
            .build()

        val modBuilder = ModifiersBuilders.Modifiers.Builder()
            .setPadding(
                ModifiersBuilders.Padding.Builder()
                    .setStart(DimensionBuilders.dp(8f))
                    .setEnd(DimensionBuilders.dp(4f))
                    .setTop(DimensionBuilders.dp(4f))
                    .setBottom(DimensionBuilders.dp(4f))
                    .build()
            )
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

    private fun clickable(id: String): ModifiersBuilders.Clickable =
        ModifiersBuilders.Clickable.Builder()
            .setId(id)
            .setOnClick(ActionBuilders.LoadAction.Builder().build())
            .build()

    private fun signedMoney(amount: Long, nf: NumberFormat): String {
        val sign = if (amount >= 0L) "+" else "-"
        return "${sign}NT$${nf.format(abs(amount))}"
    }

    private fun formatShortDate(isoDate: String): String {
        return if (isoDate.length >= 10 && isoDate[4] == '-') isoDate.substring(5, 10) else isoDate
    }

    private fun formatShortAsOf(asOf: String): String {
        return if (asOf.length >= 10 && asOf[4] == '-') asOf.substring(5) else asOf
    }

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
