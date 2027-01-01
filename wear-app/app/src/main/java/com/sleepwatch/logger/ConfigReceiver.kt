package com.sleepwatch.logger

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Allows updating the server URL or triggering an immediate sync from ADB:
 *   adb shell am broadcast -a com.sleepwatch.logger.SET_SERVER --es url http://192.168.31.204:8765
 *   adb shell am broadcast -a com.sleepwatch.logger.SYNC_NOW
 */
class ConfigReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            "com.sleepwatch.logger.SET_SERVER" -> {
                val url = intent.getStringExtra("url")
                if (!url.isNullOrBlank()) {
                    AppPrefs.setServerUrl(context, url)
                }
            }
            "com.sleepwatch.logger.SYNC_NOW" -> {
                val svc = Intent(context, SensorLoggingService::class.java).apply {
                    action = SensorLoggingService.ACTION_SYNC
                }
                context.startService(svc)
            }
        }
    }
}
