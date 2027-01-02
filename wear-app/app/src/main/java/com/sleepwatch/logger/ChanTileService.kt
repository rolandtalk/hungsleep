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
import androidx.wear.tiles.EventBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Read-only Elephant-Chan Wear OS Tile for Mom on TV (https://tv.usdollar.win).
 * - Left Ear represents TV Status (periwinkle blue when OFF, glows orange when TV Active / 老媽電視中).
 * - Right Ear represents Bulb Status (periwinkle blue when OFF, glows warm gold when Bulb is ON).
 * - Tapping Chan's face triggers a read-only live status sync from ropihung.
 */
class ChanTileService : TileService() {

    companion object {
        private const val RESOURCES_VERSION = "8"
        private const val ID_ELEPHANT_TV0_BULB0 = "chan_elephant_tv0_bulb0"
        private const val ID_ELEPHANT_TV1_BULB0 = "chan_elephant_tv1_bulb0"
        private const val ID_ELEPHANT_TV0_BULB1 = "chan_elephant_tv0_bulb1"
        private const val ID_ELEPHANT_TV1_BULB1 = "chan_elephant_tv1_bulb1"
        private const val ID_ELEPHANT_OFFLINE = "chan_elephant_offline"
        private const val CLICK_CHAN_SYNC = "chan_face_sync"
        private const val AUTO_REFRESH_COOLDOWN_MS = 8_000L

        @Volatile
        private var lastAutoRequestMs: Long = 0L

        private val fetchExecutor = Executors.newSingleThreadExecutor()

        private const val BG_OLED = "#000000"
        private const val CYAN_STANDBY = "#38BDF8"
        private const val ORANGE_ACTIVE = "#F97316"
        private const val GOLD_BULB = "#FBBF24"
        private const val GREEN_SYNCED = "#4ADE80"
        private const val RED_OFFLINE = "#F87171"
        private const val TEXT_WHITE = "#FFFFFF"
        private const val SKY_SUB = "#93C5FD"
        private const val ICE_FOOTER = "#BAE6FD"
    }

    override fun onTileEnterEvent(requestParams: EventBuilders.TileEnterEvent) {
        val now = System.currentTimeMillis()
        val lastSynced = TvChanClient.getCached(applicationContext).syncedAtMs
        if (now - lastSynced >= AUTO_REFRESH_COOLDOWN_MS && now - lastAutoRequestMs >= AUTO_REFRESH_COOLDOWN_MS) {
            lastAutoRequestMs = now
            getUpdater(applicationContext).requestUpdate(ChanTileService::class.java)
        }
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
                .addIdToImageMapping(ID_ELEPHANT_TV0_BULB0, resImage(R.drawable.chan_elephant_tv0_bulb0))
                .addIdToImageMapping(ID_ELEPHANT_TV1_BULB0, resImage(R.drawable.chan_elephant_tv1_bulb0))
                .addIdToImageMapping(ID_ELEPHANT_TV0_BULB1, resImage(R.drawable.chan_elephant_tv0_bulb1))
                .addIdToImageMapping(ID_ELEPHANT_TV1_BULB1, resImage(R.drawable.chan_elephant_tv1_bulb1))
                .addIdToImageMapping(ID_ELEPHANT_OFFLINE, resImage(R.drawable.chan_elephant_offline))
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
            !s.ok -> ID_ELEPHANT_OFFLINE
            s.tvActive && s.bulbOn -> ID_ELEPHANT_TV1_BULB1
            s.tvActive && !s.bulbOn -> ID_ELEPHANT_TV1_BULB0
            !s.tvActive && s.bulbOn -> ID_ELEPHANT_TV0_BULB1
            else -> ID_ELEPHANT_TV0_BULB0
        }

        val dotText = when {
            !s.ok -> "○ OFFLINE"
            s.tvActive -> "● ON"
            else -> "○ STANDBY"
        }
        val dotColor = when {
            !s.ok -> RED_OFFLINE
            s.tvActive -> ORANGE_ACTIVE
            else -> CYAN_STANDBY
        }

        val topHeader = LayoutElementBuilders.Row.Builder()
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(textEl("Mom on TV", 10.5f, TEXT_WHITE, bold = true))
            .addContent(textEl(" · ", 10.5f, "#7DD3FC", bold = true))
            .addContent(textEl(dotText, 10.2f, dotColor, bold = true))
            .build()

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
                    .setWidth(DimensionBuilders.dp(194f))
                    .setHeight(DimensionBuilders.dp(105f))
                    .setContentScaleMode(LayoutElementBuilders.CONTENT_SCALE_MODE_FIT)
                    .build()
            )
            .build()

        val wattsStr = String.format(Locale.US, "%.1fW", s.tvWatts)
        val tvLabel = if (s.tvActive) "◀ TV ON $wattsStr" else "◀ TV OFF $wattsStr"
        val tvColor = if (s.tvActive) ORANGE_ACTIVE else TEXT_WHITE
        val bulbLabel = if (s.bulbOn) "Bulb ON ▶" else "Bulb OFF ▶"
        val bulbColor = if (s.bulbOn) GOLD_BULB else TEXT_WHITE

        val earStatusRow = LayoutElementBuilders.Row.Builder()
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(textEl(tvLabel, 10.4f, tvColor, bold = true))
            .addContent(textEl(" · ", 10.0f, "#94A3B8", bold = true))
            .addContent(textEl(bulbLabel, 10.4f, bulbColor, bold = true))
            .build()

        val luxText = if (s.luxOnline) {
            String.format(Locale.US, "%.1f lux", s.luxValue)
        } else {
            "lux --"
        }

        val infoLineText = when {
            !s.ok -> "無法連線 tv.usdollar.win"
            s.tvActive -> "Hi! 老媽電視中 · $luxText"
            s.lastSessionLabel.isNotEmpty() -> "${s.lastSessionLabel} · $luxText"
            else -> luxText
        }
        val infoLineColor = when {
            !s.ok -> RED_OFFLINE
            s.tvActive -> ORANGE_ACTIVE
            else -> SKY_SUB
        }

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
            else -> ICE_FOOTER
        }

        val col = LayoutElementBuilders.Column.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .addContent(topHeader)
            .addContent(vSpacer(4f))
            .addContent(chanFace)
            .addContent(vSpacer(4f))
            .addContent(earStatusRow)
            .addContent(vSpacer(3f))
            .addContent(textEl(infoLineText, 9.2f, infoLineColor, bold = s.tvActive))
            .addContent(vSpacer(3f))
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
                            .setAll(DimensionBuilders.dp(6f))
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
            .setFreshnessIntervalMillis(0L)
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
