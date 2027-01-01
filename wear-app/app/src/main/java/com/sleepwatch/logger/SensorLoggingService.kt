package com.sleepwatch.logger

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.wear.tiles.TileService
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.util.Locale
import java.util.concurrent.Executors
import java.util.zip.GZIPOutputStream
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.sqrt

object LiveState {
    @Volatile var isRunning: Boolean = false
    @Volatile var isRawMode: Boolean = false
    @Volatile var lastHrBpm: Double? = null
    @Volatile var lastOnBody: Boolean = true
    @Volatile var lastEnmoMg: Double? = null
    @Volatile var lastAngleZDeg: Double? = null
    @Volatile var epochsRecordedSession: Int = 0
}

class SensorLoggingService : Service(), SensorEventListener {

    companion object {
        const val ACTION_START = "com.sleepwatch.logger.ACTION_START"
        const val ACTION_STOP = "com.sleepwatch.logger.ACTION_STOP"
        const val ACTION_SYNC = "com.sleepwatch.logger.ACTION_SYNC"
        const val ACTION_ALARM_SYNC = "com.sleepwatch.logger.ACTION_ALARM_SYNC"
        const val ACTION_SET_RAW = "com.sleepwatch.logger.ACTION_SET_RAW"
        const val EXTRA_RAW_ENABLED = "raw_enabled"

        private const val CHANNEL_ID = "sleep_logger_channel"
        private const val NOTIF_ID = 1001
        private const val ALARM_REQ_CODE = 2001
        private const val SYNC_INTERVAL_MS = 5L * 60L * 1000L // 5 minutes
        private const val RAW_ROTATE_MS = 5L * 60L * 1000L // rotate gzip chunk every 5 min
    }

    private lateinit var sensorManager: SensorManager
    private lateinit var alarmManager: AlarmManager
    private lateinit var powerManager: PowerManager
    private lateinit var store: LocalStore
    private lateinit var syncClient: SyncClient
    private val aggregator = EpochAggregator(30_000L)

    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null
    private val syncExecutor = Executors.newSingleThreadExecutor()

    private var rawFile: File? = null
    private var rawWriter: BufferedWriter? = null
    private var rawChunkStartMs: Long = 0L

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_POWER_CONNECTED) {
                // Watch was just placed on charging base: flush completed raw 25 Hz files + epochs
                rotateRawFileIfNeeded(force = true)
                triggerSyncAsync(uploadRaw = true)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        alarmManager = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        store = LocalStore(this)
        syncClient = SyncClient(this, store)
        createNotificationChannel()
        registerReceiver(powerReceiver, IntentFilter(Intent.ACTION_POWER_CONNECTED))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopLogging()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SYNC -> {
                // Manual Sync Now: upload epochs, plus raw 25Hz only if on charging base
                rotateRawFileIfNeeded(force = true)
                triggerSyncAsync(uploadRaw = SyncClient.isOnCharger(this))
                if (LiveState.isRunning) {
                    scheduleNextSyncAlarm()
                } else {
                    stopSelf()
                }
                return START_STICKY
            }
            ACTION_ALARM_SYNC -> {
                // Periodic background sync: epochs always, raw 25Hz ONLY when on charging base
                rotateRawFileIfNeeded(force = true)
                triggerSyncAsync(uploadRaw = SyncClient.isOnCharger(this))
                if (LiveState.isRunning) {
                    scheduleNextSyncAlarm()
                }
                return START_STICKY
            }
            ACTION_SET_RAW -> {
                val enabled = intent.getBooleanExtra(EXTRA_RAW_ENABLED, false)
                AppPrefs.setRawModeEnabled(this, enabled)
                LiveState.isRawMode = enabled
                if (LiveState.isRunning) {
                    reconfigureSensors()
                }
                return START_STICKY
            }
            else -> {
                startForegroundWithNotification()
                if (!LiveState.isRunning) {
                    startLogging()
                }
                return START_STICKY
            }
        }
    }

    private fun startForegroundWithNotification() {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val rawLabel = if (AppPrefs.isRawModeEnabled(this)) "30s + Raw 25Hz" else "30s epochs"
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Sleep Logger Active")
            .setContentText("Recording $rawLabel (HR + Motion + Off-Body)")
            .setSmallIcon(R.drawable.ic_sleep_pulse)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun startLogging() {
        LiveState.isRunning = true
        LiveState.isRawMode = AppPrefs.isRawModeEnabled(this)
        LiveState.epochsRecordedSession = 0

        sensorThread = HandlerThread("SleepSensorThread").apply { start() }
        sensorHandler = Handler(sensorThread!!.looper)
        reconfigureSensors()
        scheduleNextSyncAlarm()
        triggerSyncAsync(uploadRaw = SyncClient.isOnCharger(this))
        requestTileRefresh()
    }

    private fun reconfigureSensors() {
        sensorManager.unregisterListener(this)
        val rawMode = AppPrefs.isRawModeEnabled(this)
        LiveState.isRawMode = rawMode
        if (!rawMode) {
            closeRawWriter()
        } else {
            rotateRawFileIfNeeded(force = true)
        }

        // 1. Accelerometer: 10 Hz / 30s batching in epoch mode; 25 Hz / 5s batching in raw mode
        val accSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (accSensor != null) {
            val samplingUs = if (rawMode) 40_000 else 100_000 // 25 Hz vs 10 Hz
            val batchUs = if (rawMode) 5_000_000 else 30_000_000 // 5s vs 30s hardware FIFO batch
            sensorManager.registerListener(this, accSensor, samplingUs, batchUs, sensorHandler)
        }

        // 2. Heart rate (1 Hz, 30s batch)
        val hrSensor = sensorManager.getDefaultSensor(Sensor.TYPE_HEART_RATE)
        if (hrSensor != null) {
            sensorManager.registerListener(this, hrSensor, 1_000_000, 30_000_000, sensorHandler)
        }

        // 3. Low-latency off-body detect (type 34)
        val offBodySensor = sensorManager.getDefaultSensor(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT)
        if (offBodySensor != null) {
            sensorManager.registerListener(this, offBodySensor, SensorManager.SENSOR_DELAY_NORMAL, 0, sensorHandler)
        }

        startForegroundWithNotification()
    }

    private fun stopLogging() {
        LiveState.isRunning = false
        cancelSyncAlarm()
        sensorHandler?.removeCallbacksAndMessages(null)
        sensorManager.unregisterListener(this)
        aggregator.forceFlush(System.currentTimeMillis())?.let { store.insertEpoch(it) }
        closeRawWriter()
        triggerSyncAsync(uploadRaw = SyncClient.isOnCharger(this))
        sensorThread?.quitSafely()
        sensorThread = null
        sensorHandler = null
        requestTileRefresh()
    }

    override fun onSensorChanged(event: SensorEvent) {
        val nowMs = System.currentTimeMillis()
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                val ax = event.values[0]
                val ay = event.values[1]
                val az = event.values[2]
                val g = 9.80665
                val gx = ax / g; val gy = ay / g; val gz = az / g
                val mag = sqrt(gx * gx + gy * gy + gz * gz)
                LiveState.lastEnmoMg = max(0.0, mag - 1.0) * 1000.0
                LiveState.lastAngleZDeg = Math.toDegrees(atan2(gz, sqrt(gx * gx + gy * gy)))

                if (LiveState.isRawMode) {
                    writeRawLine(
                        String.format(
                            Locale.US,
                            "{\"t\":%d,\"s\":\"acc\",\"x\":%.4f,\"y\":%.4f,\"z\":%.4f}",
                            nowMs, ax, ay, az
                        )
                    )
                }

                aggregator.onAccelerometer(nowMs, ax, ay, az)?.let { completed ->
                    store.insertEpoch(completed)
                    LiveState.epochsRecordedSession++
                }
            }

            Sensor.TYPE_HEART_RATE -> {
                val bpm = event.values[0].toDouble()
                if (bpm in 25.0..240.0) {
                    LiveState.lastHrBpm = bpm
                }
                if (LiveState.isRawMode) {
                    writeRawLine(
                        String.format(
                            Locale.US,
                            "{\"t\":%d,\"s\":\"hr\",\"bpm\":%.1f,\"acc\":%d}",
                            nowMs, bpm, event.accuracy
                        )
                    )
                }
                aggregator.onHeartRate(nowMs, bpm)?.let { completed ->
                    store.insertEpoch(completed)
                    LiveState.epochsRecordedSession++
                }
            }

            Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT -> {
                val onBody = event.values[0] != 0.0f
                LiveState.lastOnBody = onBody
                aggregator.onOffBodyChanged(onBody)
                if (LiveState.isRawMode) {
                    writeRawLine("{\"t\":$nowMs,\"s\":\"wear\",\"on_body\":$onBody}")
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    @Synchronized
    private fun writeRawLine(line: String) {
        try {
            rotateRawFileIfNeeded(force = false)
            rawWriter?.apply {
                write(line)
                newLine()
            }
        } catch (_: Exception) {
        }
    }

    @Synchronized
    private fun rotateRawFileIfNeeded(force: Boolean) {
        if (!LiveState.isRawMode) {
            closeRawWriter()
            return
        }
        val now = System.currentTimeMillis()
        if (rawWriter != null && !force && (now - rawChunkStartMs) < RAW_ROTATE_MS) return
        closeRawWriter()
        pruneRawStorageIfNeeded(maxBytes = 150L * 1024L * 1024L)
        val f = File(store.getRawDir(), "raw_$now.jsonl.gz")
        rawFile = f
        rawChunkStartMs = now
        rawWriter = BufferedWriter(OutputStreamWriter(GZIPOutputStream(FileOutputStream(f)), Charsets.UTF_8))
    }

    private fun pruneRawStorageIfNeeded(maxBytes: Long) {
        val files = store.getRawDir().listFiles()?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (total <= maxBytes) break
            total -= f.length()
            f.delete()
        }
    }

    @Synchronized
    private fun closeRawWriter() {
        try {
            rawWriter?.flush()
            rawWriter?.close()
        } catch (_: Exception) {
        } finally {
            rawWriter = null
            rawFile = null
        }
    }

    private fun syncAlarmPendingIntent(): PendingIntent {
        val intent = Intent(this, SensorLoggingService::class.java).apply {
            action = ACTION_ALARM_SYNC
        }
        return PendingIntent.getService(
            this,
            ALARM_REQ_CODE,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun scheduleNextSyncAlarm() {
        val triggerAt = SystemClock.elapsedRealtime() + SYNC_INTERVAL_MS
        alarmManager.setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            triggerAt,
            syncAlarmPendingIntent()
        )
    }

    private fun cancelSyncAlarm() {
        alarmManager.cancel(syncAlarmPendingIntent())
    }

    private fun requestTileRefresh() {
        try {
            val updater = TileService.getUpdater(this)
            updater.requestUpdate(SleepTileService::class.java)
            updater.requestUpdate(TodayGainTileService::class.java)
            updater.requestUpdate(ChanTileService::class.java)
            updater.requestUpdate(PortanahungTileService::class.java)
        } catch (_: Exception) {
        }
    }

    private fun triggerSyncAsync(uploadRaw: Boolean = SyncClient.isOnCharger(this)) {
        val activeFile = synchronized(this) { rawFile }
        syncExecutor.execute {
            val wl = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SleepLogger:Sync")
            try {
                wl.acquire(30_000L)
                syncClient.syncAll(activeFile, uploadRaw = uploadRaw)
                requestTileRefresh()
            } finally {
                if (wl.isHeld) wl.release()
            }
        }
    }

    private fun createNotificationChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Sleep Sensor Logging",
            NotificationManager.IMPORTANCE_LOW
        )
        mgr.createNotificationChannel(ch)
    }

    override fun onDestroy() {
        try { unregisterReceiver(powerReceiver) } catch (_: Exception) {}
        if (LiveState.isRunning) {
            stopLogging()
        }
        syncExecutor.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
