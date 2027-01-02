package com.hungsleep.hcsync

import android.os.Bundle
import android.text.format.DateFormat
import android.widget.Button
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvPermSummary: TextView
    private lateinit var tvMetrics: TextView
    private lateinit var tvLastSync: TextView
    private lateinit var btnGrant: Button
    private lateinit var btnSyncNow: Button
    private lateinit var switchAuto: Switch

    private val requestPermissions = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) { _ ->
        refreshPermissionStatus()
        runSyncNow(lookbackDays = 14L)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvPermSummary = findViewById(R.id.tvPermSummary)
        tvMetrics = findViewById(R.id.tvMetrics)
        tvLastSync = findViewById(R.id.tvLastSync)
        btnGrant = findViewById(R.id.btnGrant)
        btnSyncNow = findViewById(R.id.btnSyncNow)
        switchAuto = findViewById(R.id.switchAuto)

        val autoEnabled = HealthConnectSyncManager.isAutoSyncEnabled(this)
        switchAuto.isChecked = autoEnabled
        if (autoEnabled) {
            SyncWorker.schedule(this)
        }

        switchAuto.setOnCheckedChangeListener { _, isChecked ->
            HealthConnectSyncManager.setAutoSyncEnabled(this, isChecked)
            if (isChecked) {
                SyncWorker.schedule(this)
            } else {
                SyncWorker.cancel(this)
            }
        }

        btnGrant.setOnClickListener {
            requestPermissions.launch(HealthConnectSyncManager.ALL_PERMISSIONS)
        }

        btnSyncNow.setOnClickListener {
            runSyncNow(lookbackDays = 14L)
        }

        renderCached(HealthConnectSyncManager.getLastCached(this))
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatus()
    }

    private fun refreshPermissionStatus() {
        val sdkStatus = HealthConnectClient.getSdkStatus(this)
        if (sdkStatus != HealthConnectClient.SDK_AVAILABLE) {
            tvStatus.text = "Health Connect not installed / unavailable"
            btnGrant.isEnabled = false
            btnSyncNow.isEnabled = false
            return
        }
        val client = HealthConnectClient.getOrCreate(this)
        lifecycleScope.launch {
            val granted = try {
                client.permissionController.getGrantedPermissions()
            } catch (_: Exception) {
                emptySet()
            }
            val coreGranted = HealthConnectSyncManager.CORE_PERMISSIONS.count { it in granted }
            val bgGranted = HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND in granted
            tvStatus.text = if (coreGranted > 0) {
                "Connected to Health Connect"
            } else {
                "Tap 'Grant Permissions' to connect Fitbit → Health Connect"
            }
            val bgText = if (bgGranted) "Background ✓" else "Background off"
            tvPermSummary.text = "Metrics granted: $coreGranted / ${HealthConnectSyncManager.CORE_PERMISSIONS.size}  ·  $bgText"
            btnGrant.isEnabled = true
            btnSyncNow.isEnabled = coreGranted > 0
        }
    }

    private fun runSyncNow(lookbackDays: Long) {
        btnSyncNow.isEnabled = false
        tvLastSync.text = "Syncing last ${lookbackDays}d to hungsleep.usdollar.win..."
        lifecycleScope.launch {
            val res = HealthConnectSyncManager.syncDays(this@MainActivity, lookbackDays)
            renderCached(res)
            btnSyncNow.isEnabled = true
        }
    }

    private fun renderCached(s: SyncSummary) {
        val hrvStr = s.latestHrv?.let { String.format(Locale.US, "%.0f ms", it) } ?: "--"
        val spo2Str = s.latestSpo2?.let { String.format(Locale.US, "%.0f%%", it) } ?: "--"
        val brStr = s.latestBr?.let { String.format(Locale.US, "%.1f/m", it) } ?: "--"
        val tempStr = s.latestTemp?.let { String.format(Locale.US, "%+.1f°C", it) } ?: "--"
        tvMetrics.text = "HRV: $hrvStr   ·   SpO2: $spo2Str\nBreathing: $brStr   ·   Skin Temp: $tempStr"

        val timePart = if (s.syncedAtMs > 0L) {
            " (${DateFormat.format("MM-dd HH:mm", s.syncedAtMs)})"
        } else {
            ""
        }
        tvLastSync.text = "${s.message}$timePart"
    }
}
