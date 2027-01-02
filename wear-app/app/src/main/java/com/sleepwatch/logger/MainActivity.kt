package com.sleepwatch.logger

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var store: LocalStore
    private lateinit var tvStatus: TextView
    private lateinit var tvRestHero: TextView
    private lateinit var tvSleepNapSplit: TextView
    private lateinit var tvLiveHr: TextView
    private lateinit var tvWearBadge: TextView
    private lateinit var tvMotionMetrics: TextView
    private lateinit var tvCollectedCount: TextView
    private lateinit var tvCollectedHr: TextView
    private lateinit var tvQueueMetrics: TextView
    private lateinit var tvServerInfo: TextView
    private lateinit var tvSyncStatus: TextView
    private lateinit var recentEpochsContainer: LinearLayout
    private lateinit var btnToggleLogging: Button
    private lateinit var btnSyncNow: Button
    private lateinit var switchRawMode: Switch

    private val uiHandler = Handler(Looper.getMainLooper())
    private val uiRefresh = object : Runnable {
        override fun run() {
            refreshUi()
            uiHandler.postDelayed(this, 1500L)
        }
    }

    private val bgHealthPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        startLoggingService()
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        val bgPerm = if (Build.VERSION.SDK_INT >= 36) {
            "android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND"
        } else {
            Manifest.permission.BODY_SENSORS_BACKGROUND
        }
        if (ContextCompat.checkSelfPermission(this, bgPerm) != PackageManager.PERMISSION_GRANTED) {
            bgHealthPermissionLauncher.launch(bgPerm)
        } else {
            startLoggingService()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        store = LocalStore(this)

        tvStatus = findViewById(R.id.tvStatus)
        tvRestHero = findViewById(R.id.tvRestHero)
        tvSleepNapSplit = findViewById(R.id.tvSleepNapSplit)
        tvLiveHr = findViewById(R.id.tvLiveHr)
        tvWearBadge = findViewById(R.id.tvWearBadge)
        tvMotionMetrics = findViewById(R.id.tvMotionMetrics)
        tvCollectedCount = findViewById(R.id.tvCollectedCount)
        tvCollectedHr = findViewById(R.id.tvCollectedHr)
        tvQueueMetrics = findViewById(R.id.tvQueueMetrics)
        tvServerInfo = findViewById(R.id.tvServerInfo)
        tvSyncStatus = findViewById(R.id.tvSyncStatus)
        recentEpochsContainer = findViewById(R.id.recentEpochsContainer)
        btnToggleLogging = findViewById(R.id.btnToggleLogging)
        btnSyncNow = findViewById(R.id.btnSyncNow)
        switchRawMode = findViewById(R.id.switchRawMode)

        switchRawMode.isChecked = AppPrefs.isRawModeEnabled(this)
        switchRawMode.setOnCheckedChangeListener { _, isChecked ->
            AppPrefs.setRawModeEnabled(this, isChecked)
            if (LiveState.isRunning) {
                val i = Intent(this, SensorLoggingService::class.java).apply {
                    action = SensorLoggingService.ACTION_SET_RAW
                    putExtra(SensorLoggingService.EXTRA_RAW_ENABLED, isChecked)
                }
                startForegroundService(i)
            }
        }

        btnToggleLogging.setOnClickListener {
            if (LiveState.isRunning) {
                AppPrefs.setAutoLoggingEnabled(this, false)
                val i = Intent(this, SensorLoggingService::class.java).apply {
                    action = SensorLoggingService.ACTION_STOP
                }
                startService(i)
            } else {
                AppPrefs.setAutoLoggingEnabled(this, true)
                requestPermissionsAndStart()
            }
        }

        btnSyncNow.setOnClickListener {
            tvSyncStatus.text = "Syncing..."
            val i = Intent(this, SensorLoggingService::class.java).apply {
                action = SensorLoggingService.ACTION_SYNC
            }
            if (LiveState.isRunning) {
                startService(i)
            } else {
                Thread {
                    SyncClient(this, store).syncAll(null, uploadRaw = SyncClient.isOnCharger(this))
                    try {
                        androidx.wear.tiles.TileService.getUpdater(this)
                            .requestUpdate(SleepTileService::class.java)
                    } catch (_: Exception) {}
                    runOnUiThread { refreshUi() }
                }.start()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (AppPrefs.isAutoLoggingEnabled(this) && !LiveState.isRunning && hasCorePermissions()) {
            startLoggingService()
        }
        uiHandler.post(uiRefresh)
    }

    private fun hasCorePermissions(): Boolean {
        val hrPerm = if (Build.VERSION.SDK_INT >= 36) {
            "android.permission.health.READ_HEART_RATE"
        } else {
            Manifest.permission.BODY_SENSORS
        }
        return ContextCompat.checkSelfPermission(this, hrPerm) == PackageManager.PERMISSION_GRANTED
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(uiRefresh)
    }

    private fun requestPermissionsAndStart() {
        val needed = mutableListOf<String>()
        val hrPerm = if (Build.VERSION.SDK_INT >= 36) {
            "android.permission.health.READ_HEART_RATE"
        } else {
            Manifest.permission.BODY_SENSORS
        }
        if (ContextCompat.checkSelfPermission(this, hrPerm) != PackageManager.PERMISSION_GRANTED) {
            needed.add(hrPerm)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACTIVITY_RECOGNITION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            startLoggingService()
        }
    }

    private fun startLoggingService() {
        val i = Intent(this, SensorLoggingService::class.java).apply {
            action = SensorLoggingService.ACTION_START
        }
        startForegroundService(i)
        refreshUi()
    }

    private fun refreshUi() {
        val running = LiveState.isRunning
        tvStatus.text = if (running) {
            val base = if (LiveState.isRawMode) "● LOGGING (30s+25Hz)" else "● LOGGING (30s)"
            val wu = if (LiveState.usingWakeupSensors) " · WU" else ""
            "$base$wu"
        } else {
            "○ STOPPED"
        }
        tvStatus.setTextColor(if (running) Color.parseColor("#2CD456") else Color.parseColor("#FF5E6C"))

        btnToggleLogging.text = if (running) "Stop Logging" else "Start 24/7 Logging"
        btnToggleLogging.backgroundTintList = ColorStateList.valueOf(
            if (running) Color.parseColor("#FF5E6C") else Color.parseColor("#2CD456")
        )
        btnToggleLogging.setTextColor(if (running) Color.WHITE else Color.parseColor("#041008"))

        val rest = AppPrefs.getRestSummary(this)
        tvRestHero.text = "Rest: ${SleepTileService.fmtDur(rest.totalRestMin)}"
        tvSleepNapSplit.text = "Sleep ${SleepTileService.fmtDur(rest.mainSleepMin)} · Naps ${SleepTileService.fmtDur(rest.napMin)} (${rest.napCount})"

        val hrStr = LiveState.lastHrBpm?.let { String.format(Locale.US, "♥ %.0f bpm", it) } ?: "♥ -- bpm"
        tvLiveHr.text = hrStr

        if (LiveState.lastOnBody) {
            tvWearBadge.text = "ON WRIST"
            tvWearBadge.setTextColor(Color.parseColor("#2CD456"))
        } else {
            tvWearBadge.text = "OFF WRIST"
            tvWearBadge.setTextColor(Color.parseColor("#FF5E6C"))
        }

        val enmoStr = LiveState.lastEnmoMg?.let { String.format(Locale.US, "%.1f mg", it) } ?: "-- mg"
        val angStr = LiveState.lastAngleZDeg?.let { String.format(Locale.US, "%.0f°", it) } ?: "--°"
        val hrvStr = LiveState.lastHrvRmssdMs?.let { String.format(Locale.US, " | HRV %.0fms", it) } ?: ""
        tvMotionMetrics.text = "ENMO: $enmoStr | $angStr$hrvStr"

        // 24-hour collected data summary from local watch SQLite
        val summary = store.getCollectedSummary24h()
        val totalMin = summary.totalEpochs * 0.5
        val wornMin = summary.onBodyEpochs * 0.5
        tvCollectedCount.text = String.format(
            Locale.US,
            "%d ep (%.1fm)  ·  %.1fm worn",
            summary.totalEpochs, totalMin, wornMin
        )

        val hrRange = if (summary.hrMin != null && summary.hrMax != null && summary.hrAvg != null) {
            String.format(Locale.US, "HR %.0f–%.0f (avg %.0f)", summary.hrMin, summary.hrMax, summary.hrAvg)
        } else {
            "HR --"
        }
        val spanStr = if (summary.firstTsMs != null && summary.lastTsMs != null) {
            "${DateFormat.format("HH:mm", summary.firstTsMs)}–${DateFormat.format("HH:mm", summary.lastTsMs)}"
        } else {
            "--"
        }
        tvCollectedHr.text = "$hrRange  |  $spanStr"

        val rawFiles = store.getRawDir().listFiles()?.size ?: 0
        val onBase = SyncClient.isOnCharger(this)
        val rawTag = if (onBase) "Raw: $rawFiles (base)" else "Raw: $rawFiles (wait base)"
        tvQueueMetrics.text = "Synced: ${summary.syncedEpochs} | Pend: ${summary.pendingEpochs} | $rawTag"
        tvSyncStatus.text = "Last sync: ${AppPrefs.getLastSyncMessage(this)}"
        tvServerInfo.text = AppPrefs.getServerUrl(this)

        renderRecentEpochs(store.getRecentEpochs(12))
    }

    private fun renderRecentEpochs(items: List<StoredEpoch>) {
        recentEpochsContainer.removeAllViews()
        if (items.isEmpty()) {
            val empty = TextView(this).apply {
                text = "No epochs collected yet"
                setTextColor(Color.parseColor("#6F8299"))
                textSize = 10.5f
                gravity = Gravity.CENTER
            }
            recentEpochsContainer.addView(empty)
            return
        }

        for (item in items) {
            val r = item.record
            val timeStr = DateFormat.format("HH:mm:ss", r.tsStartMs).toString().substring(0, 5)
            val hrStr = r.hrMean?.let { String.format(Locale.US, "%3.0fbpm", it) } ?: "  --  "
            val enmoStr = String.format(Locale.US, "%5.1fmg", r.enmoMg)
            val wearStr = if (r.onBody) "ON " else "OFF"
            val syncMark = if (item.synced) "✓" else "•"

            val row = TextView(this).apply {
                text = "$timeStr  $hrStr $enmoStr $wearStr $syncMark"
                typeface = Typeface.MONOSPACE
                textSize = 9.5f
                gravity = Gravity.CENTER
                setPadding(0, 2, 0, 2)
                setTextColor(
                    when {
                        !r.onBody -> Color.parseColor("#FF7A86")
                        item.synced -> Color.parseColor("#CFE3FA")
                        else -> Color.parseColor("#F0B429")
                    }
                )
            }
            recentEpochsContainer.addView(row)
        }
    }
}
