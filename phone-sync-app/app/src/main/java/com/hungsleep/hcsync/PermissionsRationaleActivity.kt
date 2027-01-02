package com.hungsleep.hcsync

import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class PermissionsRationaleActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 72, 48, 48)
            setBackgroundColor(0xFF03060A.toInt())
        }
        val title = TextView(this).apply {
            text = "HungSleep Sync · Privacy & Permissions"
            textSize = 20f
            setTextColor(0xFFF3F7FC.toInt())
        }
        val body = TextView(this).apply {
            text = "\nHungSleep Sync reads your Health Connect HRV (RMSSD), SpO2, Respiratory Rate, Skin Temperature, and Resting HR strictly to sync to your private self-hosted HungSleep server (https://hungsleep.usdollar.win on ropitwo).\n\nNo third-party analytics or external sharing."
            textSize = 14f
            setTextColor(0xFF9CB3CC.toInt())
        }
        val closeBtn = Button(this).apply {
            text = "Close"
            setOnClickListener { finish() }
        }
        root.addView(title)
        root.addView(body)
        root.addView(closeBtn)
        setContentView(root)
    }
}
