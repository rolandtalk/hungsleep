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
 * Elephant-Chan Wear OS Tile for Mom on TV (https://tv.usdollar.win).
 * - Left Ear represents TV Status (periwinkle blue when OFF, glows orange when TV Active / 老媽電視中).
 * - Right Ear represents & controls Bulb Status (periwinkle blue when OFF, glows warm gold when ON).
 *   Tapping the Right Ear toggles Tapo B (Bulb) via POST /api/control.
 * - Tapping Chan's center face (or left ear / footer) triggers an immediate live status sync.
 */
class ChanTileService : TileService() {

    companion object {
        private const val RESOURCES_VERSION = "7"
        private const val ID_ELEPHANT_TV0_BULB0 = "chan_elephant_tv0_bulb0"
        private const val ID_ELEPHANT_TV1_BULB0 = "chan_elephant_tv1_bulb0"
        private const val ID_ELEPHANT_TV0_BULB1 = "chan_elephant_tv0_bulb1"
        private const val ID_ELEPHANT_TV1_BULB1 = "chan_elephant_tv1_bulb1"
        private const val ID_ELEPHANT_OFFLINE = "chan_elephant_offline"
        private const val CLICK_CHAN_SYNC = "chan_face_sync"
        private const val CLICK_TOGGLE_BULB = "chan_toggle_bulb"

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

    private enum class FeedbackKind { NONE, SYNCED, BULB_TOGGLED, BULB_FAILED }

    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<TileBuilders.Tile> {
        val appCtx = applicationContext
        val clickedId = requestParams.currentState.lastClickableId
        val future = SettableFuture.create<TileBuilders.Tile>()

        fetchExecutor.execute {
            try {
                when (clickedId) {
                    CLICK_TOGGLE_BULB -> {
                        val (status, ok) = TvChanClient.toggleBulbAndRefresh(appCtx)
                        val fb = if (ok) FeedbackKind.BULB_TOGGLED else FeedbackKind.BULB_FAILED
                        future.set(buildTile(status, fb))
                    }
                    CLICK_CHAN_SYNC -> {
                        val status = TvChanClient.fetchAndCache(appCtx)
                        future.set(buildTile(status, FeedbackKind.SYNCED))
                    }
                    else -> {
                        val status = TvChanClient.fetchAndCache(appCtx)
                        future.set(buildTile(status, FeedbackKind.NONE))
                    }
                }
            } catch (_: Exception) {
                future.set(
                    buildTile(
                        TvChanClient.getCached(appCtx).copy(syncFailed = true),
                        FeedbackKind.NONE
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

    private fun clickable(id: String): ModifiersBuilders.Clickable =
        ModifiersBuilders.Clickable.Builder()
            .setId(id)
            .setOnClick(ActionBuilders.LoadAction.Builder().build())
            .build()

    private fun buildTile(s: TvChanStatus, feedback: FeedbackKind): TileBuilders.Tile {
        val syncClick = clickable(CLICK_CHAN_SYNC)
        val bulbClick = clickable(CLICK_TOGGLE_BULB)

        val faceResId = when {
            !s.ok -> ID_ELEPHANT_OFFLINE
            s.tvActive && s.bulbOn -> ID_ELEPHANT_TV1_BULB1
            s.tvActive && !s.bulbOn -> ID_ELEPHANT_TV1_BULB0
            !s.tvActive && s.bulbOn -> ID_ELEPHANT_TV0_BULB1
            else -> ID_ELEPHANT_TV0_BULB0
        }

        // Top header matching mockup: Mom on TV · O STANDBY (cyan) or ● ON (orange)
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

        val topHeader = LayoutElementBuilders.Box.Builder()
            .setModifiers(ModifiersBuilders.Modifiers.Builder().setClickable(syncClick).build())
            .addContent(
                LayoutElementBuilders.Row.Builder()
                    .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                    .addContent(textEl("Mom on TV", 10.5f, TEXT_WHITE, bold = true))
                    .addContent(textEl(" · ", 10.5f, "#7DD3FC", bold = true))
                    .addContent(textEl(dotText, 10.2f, dotColor, bold = true))
                    .build()
            )
            .build()

        // Interactive Elephant Hero (194 x 105 dp):
        // - Left Ear + Center Face (128dp wide) -> tap to sync live status
        // - Right Ear (66dp wide) -> tap to toggle Bulb (Tapo B) ON/OFF!
        val leftAndFaceTouch = LayoutElementBuilders.Box.Builder()
            .setWidth(DimensionBuilders.dp(128f))
            .setHeight(DimensionBuilders.dp(105f))
            .setModifiers(ModifiersBuilders.Modifiers.Builder().setClickable(syncClick).build())
            .build()

        val rightEarTouch = LayoutElementBuilders.Box.Builder()
            .setWidth(DimensionBuilders.dp(66f))
            .setHeight(DimensionBuilders.dp(105f))
            .setModifiers(ModifiersBuilders.Modifiers.Builder().setClickable(bulbClick).build())
            .build()

        val touchOverlay = LayoutElementBuilders.Row.Builder()
            .setWidth(DimensionBuilders.dp(194f))
            .setHeight(DimensionBuilders.dp(105f))
            .addContent(leftAndFaceTouch)
            .addContent(rightEarTouch)
            .build()

        val chanFace = LayoutElementBuilders.Box.Builder()
            .setWidth(DimensionBuilders.dp(194f))
            .setHeight(DimensionBuilders.dp(105f))
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(
                LayoutElementBuilders.Image.Builder()
                    .setResourceId(faceResId)
                    .setWidth(DimensionBuilders.dp(194f))
                    .setHeight(DimensionBuilders.dp(105f))
                    .setContentScaleMode(LayoutElementBuilders.CONTENT_SCALE_MODE_FIT)
                    .build()
            )
            .addContent(touchOverlay)
            .build()

        // Ear legend strip aligned Left (TV) <-> Right (Bulb, also tappable to toggle Bulb)
        val wattsStr = String.format(Locale.US, "%.1fW", s.tvWatts)
        val tvLabel = if (s.tvActive) "◀ TV ON $wattsStr" else "◀ TV OFF $wattsStr"
        val tvColor = if (s.tvActive) ORANGE_ACTIVE else TEXT_WHITE
        val bulbLabel = if (s.bulbOn) "Bulb ON ▶" else "Bulb OFF ▶"
        val bulbColor = if (s.bulbOn) GOLD_BULB else TEXT_WHITE

        val tvPart = LayoutElementBuilders.Box.Builder()
            .setModifiers(ModifiersBuilders.Modifiers.Builder().setClickable(syncClick).build())
            .addContent(textEl(tvLabel, 10.4f, tvColor, bold = true))
            .build()

        val bulbPart = LayoutElementBuilders.Box.Builder()
            .setModifiers(ModifiersBuilders.Modifiers.Builder().setClickable(bulbClick).build())
            .addContent(textEl(bulbLabel, 10.4f, bulbColor, bold = true))
            .build()

        val earStatusRow = LayoutElementBuilders.Row.Builder()
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(tvPart)
            .addContent(textEl(" · ", 10.0f, "#94A3B8", bold = true))
            .addContent(bulbPart)
            .build()

        // Session + Lux line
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

        // Footer feedback
        val timeText = if (s.syncedAtMs > 0L) {
            DateFormat.format("HH:mm:ss", s.syncedAtMs).toString()
        } else if (s.serverTimestamp.length >= 19) {
            s.serverTimestamp.substring(11, 19)
        } else {
            "--:--:--"
        }

        val footerText = when {
            s.syncFailed -> "Sync failed · Tap face ↻"
            feedback == FeedbackKind.BULB_FAILED -> "Bulb failed · Retry ↻"
            feedback == FeedbackKind.BULB_TOGGLED ->
                if (s.bulbOn) "✓ Bulb ON · $timeText" else "✓ Bulb OFF · $timeText"
            feedback == FeedbackKind.SYNCED -> "✓ Synced $timeText"
            else -> "Tap face ↻ · Right ear 💡"
        }
        val footerColor = when {
            s.syncFailed || feedback == FeedbackKind.BULB_FAILED -> RED_OFFLINE
            feedback == FeedbackKind.BULB_TOGGLED -> if (s.bulbOn) GOLD_BULB else GREEN_SYNCED
            feedback == FeedbackKind.SYNCED -> GREEN_SYNCED
            else -> ICE_FOOTER
        }

        val footerBox = LayoutElementBuilders.Box.Builder()
            .setModifiers(ModifiersBuilders.Modifiers.Builder().setClickable(syncClick).build())
            .addContent(
                textEl(
                    footerText,
                    8.6f,
                    footerColor,
                    bold = feedback != FeedbackKind.NONE
                )
            )
            .build()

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
            .addContent(footerBox)

        val root = LayoutElementBuilders.Box.Builder()
            .setWidth(DimensionBuilders.expand())
            .setHeight(DimensionBuilders.expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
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
