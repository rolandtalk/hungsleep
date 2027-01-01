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
import java.util.Locale
import java.util.concurrent.Executors

/**
 * M5Stack Stack-chan inspired Wear OS Tile for Mom on TV (https://tv.usdollar.win).
 * Tapping Chan's face immediately triggers a live status sync from ropihung.
 */
class ChanTileService : TileService() {

    companion object {
        private const val RESOURCES_VERSION = "1"
        private const val ID_FACE_STANDBY = "chan_face_standby"
        private const val ID_FACE_ACTIVE = "chan_face_active"
        private const val ID_FACE_OFFLINE = "chan_face_offline"
        private const val CLICK_CHAN_SYNC = "chan_face_sync"

        private val fetchExecutor = Executors.newSingleThreadExecutor()

        private const val BG_OLED = "#000000"
        private const val ORANGE_ACTIVE = "#F97316"
        private const val GREEN_SYNCED = "#4ADE80"
        private const val AMBER_LUX = "#FBBF24"
        private const val RED_OFFLINE = "#F87171"
        private const val TEXT_WHITE = "#F8FAFC"
        private const val TEXT_LIGHT = "#CBD5E1"
        private const val TEXT_MUTED = "#7B8BA0"
    }

    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<TileBuilders.Tile> {
        val appCtx = applicationContext
        val tappedFace = requestParams.currentState.lastClickableId == CLICK_CHAN_SYNC
        val future = SettableFuture.create<TileBuilders.Tile>()

        fetchExecutor.execute {
            try {
                val status = TvChanClient.fetchAndCache(appCtx)
                future.set(buildTile(status, tappedFace))
            } catch (_: Exception) {
                future.set(buildTile(TvChanClient.getCached(appCtx).copy(syncFailed = true), tappedFace))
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
                .addIdToImageMapping(ID_FACE_STANDBY, resImage(R.drawable.chan_face_standby))
                .addIdToImageMapping(ID_FACE_ACTIVE, resImage(R.drawable.chan_face_active))
                .addIdToImageMapping(ID_FACE_OFFLINE, resImage(R.drawable.chan_face_offline))
                .build()
        )
    }

    private fun resImage(resId: Int): ResourceBuilders.ImageResource =
        ResourceBuilders.ImageResource.Builder()
            .setAndroidResourceByResId(
                ResourceBuilders.AndroidImageResourceByResId.Builder()
                    .setResourceId(resId)
                    .build()
            )
            .build()

    private fun buildTile(s: TvChanStatus, justTapped: Boolean): TileBuilders.Tile {
        val syncClick = ModifiersBuilders.Clickable.Builder()
            .setId(CLICK_CHAN_SYNC)
            .setOnClick(ActionBuilders.LoadAction.Builder().build())
            .build()

        val faceResId = when {
            !s.ok -> ID_FACE_OFFLINE
            s.tvActive -> ID_FACE_ACTIVE
            else -> ID_FACE_STANDBY
        }

        // Top mini header: Mom on TV · ● ON / ○ OFF
        val dotText = when {
            !s.ok -> "○ OFFLINE"
            s.tvActive -> "● ON"
            else -> "○ STANDBY"
        }
        val dotColor = when {
            !s.ok -> RED_OFFLINE
            s.tvActive -> ORANGE_ACTIVE
            else -> TEXT_MUTED
        }

        val topHeader = LayoutElementBuilders.Row.Builder()
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(textEl("Mom on TV", 10.5f, TEXT_LIGHT, bold = true))
            .addContent(textEl(" · ", 10.5f, "#475569", bold = false))
            .addContent(textEl(dotText, 10.0f, dotColor, bold = true))
            .build()

        // Center Hero: Iconic M5Stack Stack-chan face (tap to trigger live status sync!)
        val chanFace = LayoutElementBuilders.Box.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setClickable(syncClick)
                    .build()
            )
            .addContent(
                LayoutElementBuilders.Image.Builder()
                    .setResourceId(faceResId)
                    .setWidth(DimensionBuilders.dp(158f))
                    .setHeight(DimensionBuilders.dp(79f))
                    .setContentScaleMode(LayoutElementBuilders.CONTENT_SCALE_MODE_FIT)
                    .build()
            )
            .build()

        // Primary TV status line directly beneath Chan's face
        val wattsStr = String.format(Locale.US, "%.1f W", s.tvWatts)
        val primaryText = when {
            !s.ok -> "無法連線 tv.usdollar.win"
            s.tvActive -> "Hi! 老媽電視中 · $wattsStr"
            else -> "TV OFF · $wattsStr"
        }
        val primaryColor = when {
            !s.ok -> RED_OFFLINE
            s.tvActive -> ORANGE_ACTIVE
            else -> TEXT_WHITE
        }

        // Secondary telemetry line: Bulb + CCX Camera Lux
        val bulbText = if (s.bulbOn) "Bulb ON" else "Bulb OFF"
        val bulbColor = if (s.bulbOn) AMBER_LUX else TEXT_MUTED
        val luxText = if (s.luxOnline) {
            String.format(Locale.US, "%.1f lux", s.luxValue)
        } else {
            "lux --"
        }

        val telemetryRow = LayoutElementBuilders.Row.Builder()
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(textEl(bulbText, 10.0f, bulbColor, bold = s.bulbOn))
            .addContent(textEl("  ·  ", 10.0f, "#475569", bold = false))
            .addContent(textEl(luxText, 10.0f, AMBER_LUX, bold = false))
            .build()

        // Sync footer (shows crisp confirmation when Chan's face is tapped)
        val timeText = if (s.syncedAtMs > 0L) {
            DateFormat.format("HH:mm:ss", s.syncedAtMs).toString()
        } else if (s.serverTimestamp.length >= 19) {
            s.serverTimestamp.substring(11, 19)
        } else {
            "--:--:--"
        }

        val footerText = when {
            s.syncFailed -> "Sync failed · Tap Chan ↻"
            justTapped -> "✓ Synced $timeText"
            else -> "Tap Chan · $timeText ↻"
        }
        val footerColor = when {
            s.syncFailed -> RED_OFFLINE
            justTapped -> GREEN_SYNCED
            else -> TEXT_MUTED
        }

        val col = LayoutElementBuilders.Column.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .addContent(topHeader)
            .addContent(vSpacer(5f))
            .addContent(chanFace)
            .addContent(vSpacer(6f))
            .addContent(textEl(primaryText, 12.5f, primaryColor, bold = true))
            .addContent(vSpacer(3f))
            .addContent(telemetryRow)

        if (s.lastSessionLabel.isNotEmpty()) {
            col.addContent(vSpacer(3f))
                .addContent(textEl(s.lastSessionLabel, 9.2f, "#94A3B8", bold = false))
        }

        col.addContent(vSpacer(5f))
            .addContent(textEl(footerText, 8.8f, footerColor, bold = justTapped))

        val root = LayoutElementBuilders.Box.Builder()
            .setWidth(DimensionBuilders.expand())
            .setHeight(DimensionBuilders.expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setClickable(syncClick)
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(ColorBuilders.argb(Color.parseColor(BG_OLED)))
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
            .setFreshnessIntervalMillis(120_000L)
            .setTileTimeline(timeline)
            .build()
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
}
