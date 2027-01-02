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
import kotlin.math.min
import kotlin.math.sqrt

object LiveState {
    @Volatile var isRunning: Boolean = false
    @Volatile var isRawMode: Boolean = false
    @Volatile var lastHrBpm: Double? = null
    @Volatile var lastHrvRmssdMs: Double? = null
    @Volatile var lastOnBody: Boolean = true
    @Volatile var lastEnmoMg: Double? = null
    @Volatile var lastAngleZDeg: Double? = null
    @Volatile var epochsRecordedSession: Int = 0
    @Volatile var usingWakeupSensors: Boolean = false
    @Volatile var hasHeartBeatSensor: Boolean = false
}

class SensorLoggingService : Service(), SensorEventListener {

    companion object {
        const val ACTION_START = "com.sleepwatch.logger.ACTION_START"
        const val ACTION_STOP = "com.sleepwatch.logger.ACTION_STOP"
        const val ACTION_SYNC = "com.sleepwatch.logger.ACTION_SYNC"
        const val ACTION_ALARM_SYNC = "com.sleepwatch.logger.ACTION_ALARM_SYNC"
        const val ACTION_ALARM_FLUSH = "com.sleepwatch.logger.ACTION_ALARM_FLUSH"
        const val ACTION_SET_RAW = "com.sleepwatch.logger.ACTION_SET_RAW"
        const val EXTRA_RAW_ENABLED = "raw_enabled"

        private const val CHANNEL_ID = "sleep_logger_channel"
        private const val NOTIF_ID = 1001
        private const val ALARM_REQ_CODE = 2001
        private const val FLUSH_ALARM_REQ_CODE = 2002
        private const val SYNC_INTERVAL_MS = 30L * 60L * 1000L // 30 minutes
        private const val FLUSH_INTERVAL_MS = 90L * 1000L      // 90s Doze-safe sensor FIFO drain
        private const val RAW_ROTATE_MS = 5L * 60L * 1000L     // rotate gzip chunk every 5 min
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
                sensorManager.flush(this@SensorLoggingService)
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
                // Manual Sync Now: flush FIFO first, then upload epochs (+ raw 25Hz only on charger)
                if (LiveState.isRunning) {
                    sensorManager.flush(this)
                }
                rotateRawFileIfNeeded(force = true)
                triggerSyncAsync(uploadRaw = SyncClient.isOnCharger(this))
                if (LiveState.isRunning) {
                    scheduleNextSyncAlarm()
                } else {
                    stopSelf()
                }
                return START_STICKY
            }
            ACTION_ALARM_FLUSH -> {
                // Lightweight Doze-safe sensor hub FIFO drain every 90s so 30s epochs never drop overnight
                if (LiveState.isRunning) {
                    drainSensorFifoUnderWakeLock()
                    scheduleNextFlushAlarm()
                }
                return START_STICKY
            }
            ACTION_ALARM_SYNC -> {
                // Periodic background sync: drain FIFO first, epochs always, raw 25Hz ONLY on charging base
                if (LiveState.isRunning) {
                    drainSensorFifoUnderWakeLock()
                }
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
        val modeTag = buildString {
            append(rawLabel)
            if (LiveState.usingWakeupSensors) append(" · WakeUp")
            if (LiveState.hasHeartBeatSensor) append(" · HRV")
        }
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Sleep Logger Active")
            .setContentText("Recording $modeTag")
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
        scheduleNextFlushAlarm()
        scheduleNextSyncAlarm()
        triggerSyncAsync(uploadRaw = SyncClient.isOnCharger(this))
        requestTileRefresh()
    }

    /**
     * Prefer wake-up sensor variants so the Pixel Watch 3 MCU sensor hub wakes the AP
     * cleanly before its hardware FIFO overflows during Wear OS Doze.
     */
    private fun getBestSensor(type: Int): Sensor? {
        return sensorManager.getDefaultSensor(type, true)
            ?: sensorManager.getDefaultSensor(type)
    }

    private fun safeBatchLatencyUs(sensor: Sensor, samplingUs: Int, desiredUs: Int): Int {
        val fifo = sensor.fifoMaxEventCount
        if (fifo <= 0) return desiredUs
        // Keep batch window under 70% of hardware FIFO capacity to prevent silent drops
        val fifoCapUs = ((fifo.toLong() * samplingUs.toLong()) * 7L) / 10L
        return min(desiredUs.toLong(), max(5_000_000L, fifoCapUs)).toInt()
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

        var anyWakeup = false

        // 1. Accelerometer: 10 Hz / FIFO-safe batch (up to 60s) in epoch mode; 25 Hz / 5s in raw mode
        val accSensor = getBestSensor(Sensor.TYPE_ACCELEROMETER)
        if (accSensor != null) {
            if (accSensor.isWakeUpSensor) anyWakeup = true
            val samplingUs = if (rawMode) 40_000 else 100_000 // 25 Hz vs 10 Hz
            val desiredBatchUs = if (rawMode) 5_000_000 else 60_000_000
            val batchUs = safeBatchLatencyUs(accSensor, samplingUs, desiredBatchUs)
            sensorManager.registerListener(this, accSensor, samplingUs, batchUs, sensorHandler)
        }

        // 2. Heart rate (1 Hz, wake-up preferred, up to 60s batch)
        val hrSensor = getBestSensor(Sensor.TYPE_HEART_RATE)
        if (hrSensor != null) {
            if (hrSensor.isWakeUpSensor) anyWakeup = true
            val batchUs = safeBatchLatencyUs(hrSensor, 1_000_000, 60_000_000)
            sensorManager.registerListener(this, hrSensor, 1_000_000, batchUs, sensorHandler)
        }

        // 3. Beat-to-beat Heart Beat sensor (type 31) for HRV (RMSSD / SDNN) to separate REM vs Deep
        val beatSensor = getBestSensor(Sensor.TYPE_HEART_BEAT)
        LiveState.hasHeartBeatSensor = beatSensor != null
        if (beatSensor != null) {
            if (beatSensor.isWakeUpSensor) anyWakeup = true
            val batchUs = safeBatchLatencyUs(beatSensor, 800_000, 60_000_000)
            sensorManager.registerListener(this, beatSensor, SensorManager.SENSOR_DELAY_NORMAL, batchUs, sensorHandler)
        }

        // 4. Low-latency off-body detect (type 34, wake-up preferred)
        val offBodySensor = getBestSensor(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT)
        if (offBodySensor != null) {
            if (offBodySensor.isWakeUpSensor) anyWakeup = true
            sensorManager.registerListener(this, offBodySensor, SensorManager.SENSOR_DELAY_NORMAL, 0, sensorHandler)
        }

        LiveState.usingWakeupSensors = anyWakeup
        startForegroundWithNotification()
    }

    private fun stopLogging() {
        LiveState.isRunning = false
        cancelFlushAlarm()
        cancelSyncAlarm()
        sensorManager.flush(this)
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

    /**
     * Reconstruct exact wall-clock millisecond timestamp from hardware SensorEvent.timestamp
     * so 30-90s of FIFO-batched events land in their true 30-second epochs rather than all
     * collapsing into the single delivery timestamp on CPU wakeup.
     */
    private fun eventWallTimeMs(eventTimestampNs: Long): Long {
        val nowWall = System.currentTimeMillis()
        val nowElapsedNs = SystemClock.elapsedRealtimeNanos()
        val deltaMs = (eventTimestampNs - nowElapsedNs) / 1_000_000L
        return if (deltaMs in -900_000L..5_000L) nowWall + deltaMs else nowWall
    }

    private fun persistCompletedEpoch(completed: EpochRecord) {
        store.insertEpoch(completed)
        LiveState.epochsRecordedSession++
        if (completed.hrvRmssdMs != null) {
            LiveState.lastHrvRmssdMs = completed.hrvRmssdMs
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        val sampleMs = eventWallTimeMs(event.timestamp)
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
                            sampleMs, ax, ay, az
                        )
                    )
                }

                aggregator.onAccelerometer(sampleMs, ax, ay, az)?.let { persistCompletedEpoch(it) }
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
                            sampleMs, bpm, event.accuracy
                        )
                    )
                }
                aggregator.onHeartRate(sampleMs, bpm)?.let { persistCompletedEpoch(it) }
            }

            Sensor.TYPE_HEART_BEAT -> {
                val conf = if (event.values.isNotEmpty()) event.values[0] else 1.0f
                if (LiveState.isRawMode) {
                    writeRawLine(
                        String.format(
                            Locale.US,
                            "{\"t\":%d,\"s\":\"beat\",\"conf\":%.2f}",
                            sampleMs, conf
                        )
                    )
                }
                if (conf >= 0.5f) {
                    aggregator.onHeartBeat(sampleMs)?.let { persistCompletedEpoch(it) }
                }
            }

            Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT -> {
                val onBody = event.values[0] != 0.0f
                LiveState.lastOnBody = onBody
                aggregator.onOffBodyChanged(onBody)
                if (LiveState.isRawMode) {
                    writeRawLine("{\"t\":$sampleMs,\"s\":\"wear\",\"on_body\":$onBody}")
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun drainSensorFifoUnderWakeLock() {
        val wl = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SleepLogger:FifoFlush")
        try {
            wl.acquire(2_500L)
            sensorManager.flush(this)
            // Keep brief wakelock on sensorHandler so queued FIFO callbacks finish persisting
            sensorHandler?.postDelayed({
                if (wl.isHeld) wl.release()
            }, 1_200L) ?: run {
                if (wl.isHeld) wl.release()
            }
        } catch (_: Exception) {
            if (wl.isHeld) wl.release()
        }
    }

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

    private fun flushAlarmPendingIntent(): PendingIntent {
        val intent = Intent(this, SensorLoggingService::class.java).apply {
            action = ACTION_ALARM_FLUSH
        }
        return PendingIntent.getService(
            this,
            FLUSH_ALARM_REQ_CODE,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun scheduleNextFlushAlarm() {
        val triggerAt = SystemClock.elapsedRealtime() + FLUSH_INTERVAL_MS
        alarmManager.setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            triggerAt,
            flushAlarmPendingIntent()
        )
    }

    private fun cancelFlushAlarm() {
        alarmManager.cancel(flushAlarmPendingIntent())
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
            TileService.getUpdater(this).requestUpdate(SleepTileService::class.java)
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
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Sleep Sensor Logging",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "24/7 sleep, HRV, and nap actigraphy sensor logger"
        }
        nm.createNotificationChannel(ch)
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(powerReceiver)
        } catch (_: Exception) {
        }
        if (LiveState.isRunning) {
            stopLogging()
        }
        syncExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
