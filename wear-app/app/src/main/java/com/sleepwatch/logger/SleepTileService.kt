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
import kotlin.math.roundToInt

class SleepTileService : TileService() {

    companion object {
        private const val RESOURCES_VERSION = "6"
        private const val ID_BG_OCTOPUS = "bg_octopus"

        fun fmtDur(mins: Double): String {
            val m = mins.roundToInt()
            val h = m / 60
            val r = m % 60
            return if (h > 0) String.format(Locale.US, "%dh %02dm", h, r) else "${r}m"
        }
    }

    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<TileBuilders.Tile> {
        val store = LocalStore(this)
        val local = store.getCollectedSummary24h()
        val rest = AppPrefs.getRestSummary(this)
        val running = LiveState.isRunning

        val statusText = if (running) "● LOGGING" else "○ STOPPED"
        val statusColor = if (running) Color.parseColor("#2CD456") else Color.parseColor("#FF5E6C")

        val liveOrAvgHr = when {
            LiveState.lastHrBpm != null -> String.format(Locale.US, "%.0f", LiveState.lastHrBpm)
            local.hrAvg != null -> String.format(Locale.US, "%.0f", local.hrAvg)
            else -> "--"
        }

        val restDurText = fmtDur(rest.totalRestMin)
        val sleepText = "Sleep ${fmtDur(rest.mainSleepMin)}"
        val napsText = if (rest.napCount > 0) {
            "Naps ${fmtDur(rest.napMin)} (${rest.napCount})"
        } else {
            "Naps 0m"
        }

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

        val hrRow = LayoutElementBuilders.Row.Builder()
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(textEl("♥ ", 26f, "#FF4D6D", bold = true))
            .addContent(textEl(liveOrAvgHr, 34f, "#46A8FF", bold = true))
            .addContent(textEl(" bpm", 13f, "#8CC8FF", bold = true))
            .build()

        val sleepNapRow = LayoutElementBuilders.Row.Builder()
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(textEl(sleepText, 11.5f, "#E9F1FA", bold = true))
            .addContent(textEl(" · ", 11.5f, "#6F8299", bold = true))
            .addContent(textEl(napsText, 11.5f, "#2DD4BF", bold = true))
            .build()

        val restPill = LayoutElementBuilders.Box.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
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
            .addContent(sleepNapRow)
            .addContent(spacer(6f))
            // Open Logger pill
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
                    .build()
            )
            .addContent(bgImage)
            .addContent(foregroundBox)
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
            .setFontStyle(style)
            .build()
    }

    private fun spacer(dp: Float): LayoutElementBuilders.Spacer =
        LayoutElementBuilders.Spacer.Builder()
            .setHeight(DimensionBuilders.dp(dp))
            .build()
}
