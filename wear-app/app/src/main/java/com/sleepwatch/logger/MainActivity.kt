package com.sleepwatch.logger

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.Switch
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var store: LocalStore
    private lateinit var tvStatus: TextView
    private lateinit var tvLiveMetrics: TextView
    private lateinit var tvMotionMetrics: TextView
    private lateinit var tvQueueMetrics: TextView
    private lateinit var tvServerInfo: TextView
    private lateinit var tvSyncStatus: TextView
    private lateinit var btnToggleLogging: Button
    private lateinit var btnSyncNow: Button
    private lateinit var switchRawMode: Switch

    private val uiHandler = Handler(Looper.getMainLooper())
    private val uiRefresh = object : Runnable {
        override fun run() {
            refreshUi()
            uiHandler.postDelayed(this, 1000L)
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
        // On Android 16+ (API 36+), request background health permission separately after foreground grant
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
        tvLiveMetrics = findViewById(R.id.tvLiveMetrics)
        tvMotionMetrics = findViewById(R.id.tvMotionMetrics)
        tvQueueMetrics = findViewById(R.id.tvQueueMetrics)
        tvServerInfo = findViewById(R.id.tvServerInfo)
        tvSyncStatus = findViewById(R.id.tvSyncStatus)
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
                val i = Intent(this, SensorLoggingService::class.java).apply {
                    action = SensorLoggingService.ACTION_STOP
                }
                startService(i)
            } else {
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
                    SyncClient(this, store).syncAll(null)
                    runOnUiThread { refreshUi() }
                }.start()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        uiHandler.post(uiRefresh)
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
            if (LiveState.isRawMode) "LOGGING (30s + RAW 25Hz)" else "LOGGING (30s EPOCHS)"
        } else {
            "STOPPED"
        }
        tvStatus.setTextColor(if (running) Color.parseColor("#54E6A8") else Color.parseColor("#FF7A7A"))
        btnToggleLogging.text = if (running) "Stop Logging" else "Start 24/7 Logging"

        val hrStr = LiveState.lastHrBpm?.let { String.format(Locale.US, "%.0f bpm", it) } ?: "-- bpm"
        val wearStr = if (LiveState.lastOnBody) "ON WRIST" else "OFF WRIST"
        tvLiveMetrics.text = "HR: $hrStr  |  $wearStr"

        val enmoStr = LiveState.lastEnmoMg?.let { String.format(Locale.US, "%.1f mg", it) } ?: "-- mg"
        val angStr = LiveState.lastAngleZDeg?.let { String.format(Locale.US, "%.0f°", it) } ?: "--°"
        tvMotionMetrics.text = "ENMO: $enmoStr  |  Angle: $angStr"

        val pending = store.countPendingEpochs()
        val rawFiles = store.getRawDir().listFiles()?.size ?: 0
        tvQueueMetrics.text = "Pending: $pending ep  |  Raw: $rawFiles files"

        tvServerInfo.text = "Server: ${AppPrefs.getServerUrl(this)}"
        tvSyncStatus.text = "Last sync: ${AppPrefs.getLastSyncMessage(this)}"
    }
}
