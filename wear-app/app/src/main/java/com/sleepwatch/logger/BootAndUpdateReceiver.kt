package com.sleepwatch.logger

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.wear.tiles.TileService

/**
 * Automatically resumes 24/7 logging & auto-sync after an app update (MY_PACKAGE_REPLACED)
 * or watch reboot (BOOT_COMPLETED) whenever auto-logging is enabled, and refreshes Tiles.
 */
class BootAndUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            try {
                val updater = TileService.getUpdater(context)
                updater.requestUpdate(SleepTileService::class.java)
                updater.requestUpdate(TodayGainTileService::class.java)
                updater.requestUpdate(ChanTileService::class.java)
                updater.requestUpdate(PortanahungTileService::class.java)
            } catch (_: Exception) {
            }
            if (AppPrefs.isAutoLoggingEnabled(context)) {
                try {
                    val svc = Intent(context, SensorLoggingService::class.java).apply {
                        this.action = SensorLoggingService.ACTION_START
                    }
                    ContextCompat.startForegroundService(context, svc)
                } catch (_: Exception) {
                    // Android 14+ may restrict background health FGS on cold boot until first unlock/open;
                    // MainActivity.onResume() will also auto-start immediately when opened.
                }
            }
        }
    }
}
