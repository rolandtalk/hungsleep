package com.sleepwatch.logger

import android.graphics.Color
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
        private const val RESOURCES_VERSION = "1"
        private const val CLICK_REFRESH_ID = "refresh_todaygain"

        private val fetchExecutor = Executors.newSingleThreadExecutor()

        private const val BG_DARK = "#050C08"
        private const val CARD_BG = "#0A1711"
        private const val BORDER_LINE = "#1E382B"
        private const val BADGE_BG = "#0D2016"
        private const val BADGE_BORDER = "#69B550"
        private const val TEXT_WHITE = "#F3FAF6"
        private const val TEXT_MUTED = "#8AA69A"
        private const val TEXT_SUB = "#769386"
        private const val LIME_POS = "#A6F06C"
        private const val CORAL_NEG = "#FF6B7A"
    }

    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<TileBuilders.Tile> {
        val future = SettableFuture.create<TileBuilders.Tile>()
        val appCtx = applicationContext
        fetchExecutor.execute {
            try {
                val summary = TodayGainClient.fetchAndCache(appCtx)
                future.set(buildTile(summary))
            } catch (_: Exception) {
                future.set(buildTile(TodayGainClient.getCached(appCtx)))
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

    private fun buildTile(s: TodayGainSummary): TileBuilders.Tile {
        val refreshAction = ActionBuilders.LoadAction.Builder().build()
        val clickableRefresh = ModifiersBuilders.Clickable.Builder()
            .setId(CLICK_REFRESH_ID)
            .setOnClick(refreshAction)
            .build()

        // Top header: [TG] 今天賺多少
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
            .addContent(textEl("TG", 9.5f, LIME_POS, bold = true))
            .build()

        val headerRow = LayoutElementBuilders.Row.Builder()
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(tgBadge)
            .addContent(hSpacer(6f))
            .addContent(textEl("今天賺多少", 12.5f, TEXT_WHITE, bold = true))
            .build()

        // Formatted values
        val nf = NumberFormat.getNumberInstance(Locale.US)
        val marketStr = if (s.ok) "NT$${nf.format(s.marketValue)}" else "NT$--"
        val holdingsStr = if (s.ok) "${s.holdingsCount} 檔持股" else "點擊重整"
        val costStr = if (s.ok) "NT$${nf.format(s.cost)}" else "NT$--"

        val gainStr = if (s.ok) signedMoney(s.unrealizedGain, nf) else "NT$--"
        val gainColor = if (!s.ok) TEXT_WHITE else if (s.unrealizedGain >= 0L) LIME_POS else CORAL_NEG
        val retSign = if (s.returnPct >= 0.0) "+" else ""
        val retStr = if (s.ok) String.format(Locale.US, "%s%.2f%%", retSign, s.returnPct) else "--%"

        val todayStr = if (s.ok) signedMoney(s.todayGain, nf) else "NT$--"
        val todayColor = if (!s.ok) TEXT_WHITE else if (s.todayGain >= 0L) LIME_POS else CORAL_NEG
        val priorShort = formatShortDate(s.priorDate)
        val todayNoteStr = if (priorShort.isNotEmpty()) "相對 $priorShort 收盤" else "相對昨日收盤"

        // 2x2 grid sized to fit cleanly inside the 228dp circular Pixel Watch 3 display
        val cellWidth = DimensionBuilders.dp(92f)
        val cellHeight = DimensionBuilders.dp(55f)

        val topLeft = metricCell("台股市值", marketStr, TEXT_WHITE, holdingsStr, cellWidth, cellHeight)
        val topRight = metricCell("台股成本", costStr, TEXT_WHITE, "依券商畫面成本", cellWidth, cellHeight)
        val botLeft = metricCell("未實現損益", gainStr, gainColor, retStr, cellWidth, cellHeight)
        val botRight = metricCell("本日盈虧", todayStr, todayColor, todayNoteStr, cellWidth, cellHeight)

        val vDivider = LayoutElementBuilders.Box.Builder()
            .setWidth(DimensionBuilders.dp(1f))
            .setHeight(cellHeight)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(ColorBuilders.argb(Color.parseColor(BORDER_LINE)))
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
                            .setColor(ColorBuilders.argb(Color.parseColor(BORDER_LINE)))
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
                    .addContent(rowTop)
                    .addContent(hDivider)
                    .addContent(rowBottom)
                    .build()
            )
            .build()

        val footerLabel = if (s.ok && s.asOf.isNotEmpty()) {
            "${formatShortAsOf(s.asOf)} ↻"
        } else {
            "點此更新 ↻"
        }

        val mainCol = LayoutElementBuilders.Column.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .addContent(headerRow)
            .addContent(vSpacer(8f))
            .addContent(gridCard)
            .addContent(vSpacer(6f))
            .addContent(textEl(footerLabel, 8.5f, TEXT_SUB, bold = false))
            .build()

        val root = LayoutElementBuilders.Box.Builder()
            .setWidth(DimensionBuilders.expand())
            .setHeight(DimensionBuilders.expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setClickable(clickableRefresh)
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(ColorBuilders.argb(Color.parseColor(BG_DARK)))
                            .build()
                    )
                    .build()
            )
            .addContent(mainCol)
            .build()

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

    private fun metricCell(
        label: String,
        value: String,
        valueColor: String,
        sub: String,
        width: DimensionBuilders.DpProp,
        height: DimensionBuilders.DpProp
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

        return LayoutElementBuilders.Box.Builder()
            .setWidth(width)
            .setHeight(height)
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_START)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setPadding(
                        ModifiersBuilders.Padding.Builder()
                            .setStart(DimensionBuilders.dp(8f))
                            .setEnd(DimensionBuilders.dp(4f))
                            .setTop(DimensionBuilders.dp(4f))
                            .setBottom(DimensionBuilders.dp(4f))
                            .build()
                    )
                    .build()
            )
            .addContent(col)
            .build()
    }

    private fun signedMoney(amount: Long, nf: NumberFormat): String {
        val sign = if (amount >= 0L) "+" else "-"
        return "${sign}NT$${nf.format(abs(amount))}"
    }

    private fun formatShortDate(isoDate: String): String {
        // "2026-12-30" -> "12-30"
        return if (isoDate.length >= 10 && isoDate[4] == '-') isoDate.substring(5, 10) else isoDate
    }

    private fun formatShortAsOf(asOf: String): String {
        // "2026-12-31 13:30" -> "12-31 13:30"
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
            .setOverflow(LayoutElementBuilders.TEXT_OVERFLOW_ELLIPSIZE_END)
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
