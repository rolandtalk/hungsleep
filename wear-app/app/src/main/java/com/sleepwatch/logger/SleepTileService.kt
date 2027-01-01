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
import java.util.Locale

class SleepTileService : TileService() {

    companion object {
        private const val RESOURCES_VERSION = "1"
    }

    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<TileBuilders.Tile> {
        val store = LocalStore(this)
        val summary = store.getCollectedSummary24h()
        val running = LiveState.isRunning
        val rawFiles = store.getRawDir().listFiles()?.size ?: 0
        val onBase = SyncClient.isOnCharger(this)

        val statusText = if (running) {
            if (LiveState.isRawMode) "● LOGGING (25Hz)" else "● LOGGING (30s)"
        } else {
            "○ STOPPED"
        }
        val statusColor = if (running) Color.parseColor("#2CD456") else Color.parseColor("#FF5E6C")

        val hrMain = when {
            LiveState.lastHrBpm != null -> String.format(Locale.US, "%.0f bpm", LiveState.lastHrBpm)
            summary.hrAvg != null -> String.format(Locale.US, "avg %.0f bpm", summary.hrAvg)
            else -> "-- bpm"
        }
        val wornMin = summary.onBodyEpochs * 0.5
        val collectedLine = String.format(
            Locale.US,
            "%d ep · %.0fm worn",
            summary.totalEpochs,
            wornMin
        )
        val syncLine = String.format(
            Locale.US,
            "Sync %d | Q %d | Raw %d%s",
            summary.syncedEpochs,
            summary.pendingEpochs,
            rawFiles,
            if (onBase) "*" else ""
        )

        val launchAppAction = ActionBuilders.LaunchAction.Builder()
            .setAndroidActivity(
                ActionBuilders.AndroidActivity.Builder()
                    .setPackageName(packageName)
                    .setClassName(MainActivity::class.java.name)
                    .build()
            )
            .build()

        val clickableRoot = ModifiersBuilders.Clickable.Builder()
            .setId("open_logger")
            .setOnClick(launchAppAction)
            .build()

        val root = LayoutElementBuilders.Box.Builder()
            .setWidth(DimensionBuilders.expand())
            .setHeight(DimensionBuilders.expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setClickable(clickableRoot)
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(ColorBuilders.argb(Color.parseColor("#03060A")))
                            .build()
                    )
                    .setPadding(
                        ModifiersBuilders.Padding.Builder()
                            .setAll(DimensionBuilders.dp(14f))
                            .build()
                    )
                    .build()
            )
            .addContent(
                LayoutElementBuilders.Column.Builder()
                    .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
                    .addContent(textEl("HUNG", 12f, "#2DD4BF", bold = true))
                    .addContent(spacer(4f))
                    .addContent(textEl(statusText, 12f, statusColor, bold = true))
                    .addContent(spacer(8f))
                    .addContent(textEl(hrMain, 24f, "#3898FF", bold = true))
                    .addContent(spacer(4f))
                    .addContent(textEl(collectedLine, 12f, "#F3F7FC", bold = false))
                    .addContent(spacer(2f))
                    .addContent(textEl(syncLine, 10.5f, "#8EA0B8", bold = false))
                    .addContent(spacer(10f))
                    .addContent(
                        LayoutElementBuilders.Box.Builder()
                            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
                            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                            .setModifiers(
                                ModifiersBuilders.Modifiers.Builder()
                                    .setClickable(clickableRoot)
                                    .setBackground(
                                        ModifiersBuilders.Background.Builder()
                                            .setColor(ColorBuilders.argb(Color.parseColor("#1B2A3C")))
                                            .setCorner(
                                                ModifiersBuilders.Corner.Builder()
                                                    .setRadius(DimensionBuilders.dp(16f))
                                                    .build()
                                            )
                                            .build()
                                    )
                                    .setPadding(
                                        ModifiersBuilders.Padding.Builder()
                                            .setStart(DimensionBuilders.dp(14f))
                                            .setEnd(DimensionBuilders.dp(14f))
                                            .setTop(DimensionBuilders.dp(6f))
                                            .setBottom(DimensionBuilders.dp(6f))
                                            .build()
                                    )
                                    .build()
                            )
                            .addContent(textEl("Open Logger", 11.5f, "#EAF3FF", bold = true))
                            .build()
                    )
                    .build()
            )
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

        val tile = TileBuilders.Tile.Builder()
            .setResourcesVersion(RESOURCES_VERSION)
            .setFreshnessIntervalMillis(60_000L)
            .setTileTimeline(timeline)
            .build()

        return Futures.immediateFuture(tile)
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
            .setFontStyle(style)
            .build()
    }

    private fun spacer(dp: Float): LayoutElementBuilders.Spacer =
        LayoutElementBuilders.Spacer.Builder()
            .setHeight(DimensionBuilders.dp(dp))
            .build()
}
