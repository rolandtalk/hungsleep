package com.sleepwatch.logger

import android.graphics.Color
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders
import androidx.wear.protolayout.DimensionBuilders
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.tiles.EventBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Interactive 2-Page HungSleep Tile:
 * - Page 1 (Main): HR over pink octopus, enlarged orange Rest pill (white text),
 *   Readiness score directly under Rest, and Open Logger button.
 *   Tap anywhere on screen to open Page 2 (Rest Sessions).
 * - Page 2 (Rest Sessions): Shows all detected sleep/nap bouts (start-end, duration, avg HR)
 *   plus Readiness/HRV summary. Tap anywhere or '◀ Back' to return to Page 1.
 */
class SleepTileService : TileService() {

    companion object {
        private const val RESOURCES_VERSION = "6"
        private const val ID_BG_OCTOPUS = "bg_octopus"
        private const val CLICK_OPEN_SESSIONS = "hs_open_sessions"
        private const val CLICK_BACK_MAIN = "hs_back_main"
        private const val CLICK_OPEN_LOGGER = "open_logger"
        private const val REFRESH_STALE_MS = 60_000L

        @Volatile
        private var showSessionsPage: Boolean = false

        @Volatile
        private var lastAutoFetchMs: Long = 0L

        private val fetchExecutor = Executors.newSingleThreadExecutor()

        fun fmtDur(mins: Double): String {
            val m = mins.roundToInt()
            val h = m / 60
            val r = m % 60
            return if (h > 0) String.format(Locale.US, "%dh %02dm", h, r) else "${r}m"
        }

        fun fmtDurCompact(mins: Double): String {
            val m = mins.roundToInt()
            val h = m / 60
            val r = m % 60
            return if (h > 0) String.format(Locale.US, "%dh%02dm", h, r) else "${r}m"
        }
    }

    override fun onTileEnterEvent(requestParams: EventBuilders.TileEnterEvent) {
        val now = System.currentTimeMillis()
        val cached = AppPrefs.getRestSummary(applicationContext)
        if (now - cached.syncedAtMs >= REFRESH_STALE_MS && now - lastAutoFetchMs >= 15_000L) {
            lastAutoFetchMs = now
            fetchExecutor.execute {
                if (SyncClient.fetchAndCacheRestSummary(applicationContext)) {
                    getUpdater(applicationContext).requestUpdate(SleepTileService::class.java)
                }
            }
        }
    }

    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<TileBuilders.Tile> {
        val clickedId = requestParams.currentState.lastClickableId
        when (clickedId) {
            CLICK_OPEN_SESSIONS -> showSessionsPage = true
            CLICK_BACK_MAIN -> showSessionsPage = false
        }

        val appCtx = applicationContext
        val cached = AppPrefs.getRestSummary(appCtx)
        val needFresh = clickedId == CLICK_OPEN_SESSIONS &&
            (System.currentTimeMillis() - cached.syncedAtMs >= 15_000L || cached.readinessScore == null)

        if (!needFresh) {
            return Futures.immediateFuture(buildTile(cached))
        }

        val future = SettableFuture.create<TileBuilders.Tile>()
        fetchExecutor.execute {
            try {
                SyncClient.fetchAndCacheRestSummary(appCtx)
                future.set(buildTile(AppPrefs.getRestSummary(appCtx)))
            } catch (_: Exception) {
                future.set(buildTile(AppPrefs.getRestSummary(appCtx)))
            }
        }
        return future
    }

    private fun buildTile(rest: CachedRestSummary): TileBuilders.Tile {
        val root = if (showSessionsPage) buildSessionsPage(rest) else buildMainPage(rest)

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
            .setFreshnessIntervalMillis(60_000L)
            .setTileTimeline(timeline)
            .build()
    }

    private fun readinessColor(level: String): String = when (level) {
        "fresh" -> "#2CD456"
        "good" -> "#3898FF"
        "mild_fatigue" -> "#F59E0B"
        "high_fatigue" -> "#FF5E6C"
        else -> "#94A3B8"
    }

    private fun shortReadinessLabel(level: String, fallback: String): String = when (level) {
        "fresh" -> "Fresh"
        "good" -> "Steady"
        "mild_fatigue" -> "Mild Fatigue"
        "high_fatigue" -> "Tired"
        else -> fallback
    }

    private fun buildMainPage(rest: CachedRestSummary): LayoutElementBuilders.LayoutElement {
        val store = LocalStore(this)
        val local = store.getCollectedSummary24h()
        val running = LiveState.isRunning

        val statusText = if (running) "● LOGGING" else "○ STOPPED"
        val statusColor = if (running) Color.parseColor("#2CD456") else Color.parseColor("#FF5E6C")

        val liveOrAvgHr = when {
            LiveState.lastHrBpm != null -> String.format(Locale.US, "%.0f", LiveState.lastHrBpm)
            local.hrAvg != null -> String.format(Locale.US, "%.0f", local.hrAvg)
            else -> "--"
        }

        val restDurText = fmtDur(rest.totalRestMin)

        val openSessionsClick = ModifiersBuilders.Clickable.Builder()
            .setId(CLICK_OPEN_SESSIONS)
            .setOnClick(ActionBuilders.LoadAction.Builder().build())
            .build()

        val launchAppAction = ActionBuilders.LaunchAction.Builder()
            .setAndroidActivity(
                ActionBuilders.AndroidActivity.Builder()
                    .setPackageName(packageName)
                    .setClassName(MainActivity::class.java.name)
                    .build()
            )
            .build()

        val clickableLogger = ModifiersBuilders.Clickable.Builder()
            .setId(CLICK_OPEN_LOGGER)
            .setOnClick(launchAppAction)
            .build()

        val hrRow = LayoutElementBuilders.Row.Builder()
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(textEl("♥ ", 26f, "#FF4D6D", bold = true))
            .addContent(textEl(liveOrAvgHr, 34f, "#46A8FF", bold = true))
            .addContent(textEl(" bpm", 13f, "#8CC8FF", bold = true))
            .build()

        val restPill = LayoutElementBuilders.Box.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setClickable(openSessionsClick)
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(ColorBuilders.argb(Color.parseColor("#EA580C")))
                            .setCorner(
                                ModifiersBuilders.Corner.Builder()
                                    .setRadius(DimensionBuilders.dp(12f))
                                    .build()
                            )
                            .build()
                    )
                    .setPadding(
                        ModifiersBuilders.Padding.Builder()
                            .setStart(DimensionBuilders.dp(12f))
                            .setEnd(DimensionBuilders.dp(12f))
                            .setTop(DimensionBuilders.dp(4f))
                            .setBottom(DimensionBuilders.dp(4f))
                            .build()
                    )
                    .build()
            )
            .addContent(
                LayoutElementBuilders.Row.Builder()
                    .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                    .addContent(textEl("Rest ", 17f, "#FFFFFF", bold = true))
                    .addContent(textEl(restDurText, 22f, "#FFFFFF", bold = true))
                    .build()
            )
            .build()

        val rColor = readinessColor(rest.readinessLevel)
        val rScoreStr = rest.readinessScore?.toString() ?: "--"
        val rTag = shortReadinessLabel(rest.readinessLevel, rest.readinessLabel)
        val readinessRow = LayoutElementBuilders.Row.Builder()
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(textEl("Readiness ", 11.5f, "#CBD5E1", bold = true))
            .addContent(textEl(rScoreStr, 14f, rColor, bold = true))
            .addContent(textEl(" · $rTag", 10.5f, rColor, bold = true))
            .build()

        val colBuilder = LayoutElementBuilders.Column.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .addContent(textEl("HungSleep", 11.5f, "#2DD4BF", bold = true))
            .addContent(spacer(2f))
            .addContent(textEl(statusText, 10f, statusColor, bold = true))
            .addContent(spacer(4f))
            // Hero: Heart Logo + HR
            .addContent(hrRow)
            .addContent(spacer(5f))
            // Enlarged Rest pill (white on orange)
            .addContent(restPill)
            .addContent(spacer(4f))
            // Readiness score directly under Rest
            .addContent(readinessRow)
            .addContent(spacer(6f))
            // Open Logger pill
            .addContent(
                LayoutElementBuilders.Box.Builder()
                    .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
                    .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                    .setModifiers(
                        ModifiersBuilders.Modifiers.Builder()
                            .setClickable(clickableLogger)
                            .setBackground(
                                ModifiersBuilders.Background.Builder()
                                    .setColor(ColorBuilders.argb(Color.parseColor("#1B2A3C")))
                                    .setCorner(
                                        ModifiersBuilders.Corner.Builder()
                                            .setRadius(DimensionBuilders.dp(14f))
                                            .build()
                                    )
                                    .build()
                            )
                            .setPadding(
                                ModifiersBuilders.Padding.Builder()
                                    .setStart(DimensionBuilders.dp(12f))
                                    .setEnd(DimensionBuilders.dp(12f))
                                    .setTop(DimensionBuilders.dp(5f))
                                    .setBottom(DimensionBuilders.dp(5f))
                                    .build()
                            )
                            .build()
                    )
                    .addContent(textEl("Open Logger", 10.5f, "#EAF3FF", bold = true))
                    .build()
            )

        val bgImage = LayoutElementBuilders.Image.Builder()
            .setResourceId(ID_BG_OCTOPUS)
            .setWidth(DimensionBuilders.expand())
            .setHeight(DimensionBuilders.expand())
            .setContentScaleMode(LayoutElementBuilders.CONTENT_SCALE_MODE_CROP)
            .build()

        val foregroundBox = LayoutElementBuilders.Box.Builder()
            .setWidth(DimensionBuilders.expand())
            .setHeight(DimensionBuilders.expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setPadding(
                        ModifiersBuilders.Padding.Builder()
                            .setAll(DimensionBuilders.dp(10f))
                            .build()
                    )
                    .build()
            )
            .addContent(colBuilder.build())
            .build()

        return LayoutElementBuilders.Box.Builder()
            .setWidth(DimensionBuilders.expand())
            .setHeight(DimensionBuilders.expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setClickable(openSessionsClick)
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(ColorBuilders.argb(Color.parseColor("#03060A")))
                            .build()
                    )
                    .build()
            )
            .addContent(bgImage)
            .addContent(foregroundBox)
            .build()
    }

    private fun buildSessionsPage(rest: CachedRestSummary): LayoutElementBuilders.LayoutElement {
        val backClick = ModifiersBuilders.Clickable.Builder()
            .setId(CLICK_BACK_MAIN)
            .setOnClick(ActionBuilders.LoadAction.Builder().build())
            .build()

        val col = LayoutElementBuilders.Column.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)

        // Header: Rest total (orange pill) + Readiness
        val rColor = readinessColor(rest.readinessLevel)
        val headerRow = LayoutElementBuilders.Row.Builder()
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(
                LayoutElementBuilders.Box.Builder()
                    .setModifiers(
                        ModifiersBuilders.Modifiers.Builder()
                            .setBackground(
                                ModifiersBuilders.Background.Builder()
                                    .setColor(ColorBuilders.argb(Color.parseColor("#EA580C")))
                                    .setCorner(
                                        ModifiersBuilders.Corner.Builder()
                                            .setRadius(DimensionBuilders.dp(8f))
                                            .build()
                                    )
                                    .build()
                            )
                            .setPadding(
                                ModifiersBuilders.Padding.Builder()
                                    .setStart(DimensionBuilders.dp(7f))
                                    .setEnd(DimensionBuilders.dp(7f))
                                    .setTop(DimensionBuilders.dp(2f))
                                    .setBottom(DimensionBuilders.dp(2f))
                                    .build()
                            )
                            .build()
                    )
                    .addContent(textEl("Rest ${fmtDur(rest.totalRestMin)}", 11f, "#FFFFFF", bold = true))
                    .build()
            )
            .addContent(textEl("  ", 10f, "#FFFFFF", bold = false))
            .addContent(textEl("R:${rest.readinessScore ?: "--"}", 11.5f, rColor, bold = true))
            .build()

        col.addContent(headerRow)
        col.addContent(spacer(3f))

        val subText = buildString {
            append("Sleep ${fmtDurCompact(rest.mainSleepMin)} · Naps ${fmtDurCompact(rest.napMin)} (${rest.napCount})")
            rest.hrvRmssdMs?.let { append(String.format(Locale.US, " · HRV %.0f", it)) }
        }
        col.addContent(textEl(subText, 8.8f, "#94A3B8", bold = false))
        col.addContent(spacer(4f))

        if (rest.bouts.isEmpty()) {
            col.addContent(spacer(16f))
            col.addContent(textEl("No rest sessions yet", 11.5f, "#94A3B8", bold = false))
            col.addContent(spacer(16f))
        } else {
            val maxRows = 7
            val visible = rest.bouts.take(maxRows)
            for (b in visible) {
                val dotColor = if (b.kind == "main_sleep") "#2CD456" else "#2DD4BF"
                val durStr = fmtDurCompact(b.durMin)
                val hrStr = b.avgHr?.let { String.format(Locale.US, " %.0f♥", it) } ?: ""
                val row = LayoutElementBuilders.Row.Builder()
                    .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                    .addContent(textEl("● ", 8.5f, dotColor, bold = true))
                    .addContent(textEl("${b.start}–${b.end} ", 9.8f, "#F1F5F9", bold = true))
                    .addContent(textEl(durStr, 9.8f, "#FDBA74", bold = true))
                    .addContent(textEl(hrStr, 9.2f, "#7DD3FC", bold = false))
                    .build()
                col.addContent(row)
                col.addContent(spacer(2f))
            }
            if (rest.bouts.size > maxRows) {
                col.addContent(textEl("+${rest.bouts.size - maxRows} more sessions", 8.5f, "#94A3B8", bold = false))
            }
        }

        col.addContent(spacer(5f))
        col.addContent(
            LayoutElementBuilders.Box.Builder()
                .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
                .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                .setModifiers(
                    ModifiersBuilders.Modifiers.Builder()
                        .setClickable(backClick)
                        .setBackground(
                            ModifiersBuilders.Background.Builder()
                                .setColor(ColorBuilders.argb(Color.parseColor("#1B2A3C")))
                                .setCorner(
                                    ModifiersBuilders.Corner.Builder()
                                        .setRadius(DimensionBuilders.dp(12f))
                                        .build()
                                )
                                .build()
                        )
                        .setPadding(
                            ModifiersBuilders.Padding.Builder()
                                .setStart(DimensionBuilders.dp(12f))
                                .setEnd(DimensionBuilders.dp(12f))
                                .setTop(DimensionBuilders.dp(4f))
                                .setBottom(DimensionBuilders.dp(4f))
                                .build()
                        )
                        .build()
                )
                .addContent(textEl("◀ Back", 10f, "#EAF3FF", bold = true))
                .build()
        )

        return LayoutElementBuilders.Box.Builder()
            .setWidth(DimensionBuilders.expand())
            .setHeight(DimensionBuilders.expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setClickable(backClick)
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(ColorBuilders.argb(Color.parseColor("#000000")))
                            .build()
                    )
                    .setPadding(
                        ModifiersBuilders.Padding.Builder()
                            .setAll(DimensionBuilders.dp(8f))
                            .build()
                    )
                    .build()
            )
            .addContent(col.build())
            .build()
    }

    override fun onTileResourcesRequest(
        requestParams: RequestBuilders.ResourcesRequest
    ): ListenableFuture<ResourceBuilders.Resources> {
        val bgRes = ResourceBuilders.ImageResource.Builder()
            .setAndroidResourceByResId(
                ResourceBuilders.AndroidImageResourceByResId.Builder()
                    .setResourceId(R.drawable.bg_octopus)
                    .build()
            )
            .build()
        return Futures.immediateFuture(
            ResourceBuilders.Resources.Builder()
                .setVersion(RESOURCES_VERSION)
                .addIdToImageMapping(ID_BG_OCTOPUS, bgRes)
                .build()
        )
    }

    private fun textEl(value: String, sp: Float, hexColor: String, bold: Boolean): LayoutElementBuilders.Text =
        textEl(value, sp, Color.parseColor(hexColor), bold)

    private fun textEl(value: String, sp: Float, argbColor: Int, bold: Boolean): LayoutElementBuilders.Text {
        val style = LayoutElementBuilders.FontStyle.Builder()
            .setSize(DimensionBuilders.sp(sp))
            .setColor(ColorBuilders.argb(argbColor))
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

    private fun spacer(dp: Float): LayoutElementBuilders.Spacer =
        LayoutElementBuilders.Spacer.Builder()
            .setHeight(DimensionBuilders.dp(dp))
            .build()
}
