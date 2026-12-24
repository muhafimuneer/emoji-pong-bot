package com.pongbot.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    companion object {
        private const val REQ_MEDIA_PROJECTION = 1001
    }

    private lateinit var tvAccStatus: TextView
    private lateinit var tvOverlayStatus: TextView
    private lateinit var tvLastLog: TextView
    private lateinit var btnLaunch: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        scroll.addView(root)

        val title = TextView(this).apply {
            text = "Emoji Pong Bot v4 (Flight Recorder)"
            textSize = 22f
            setTextColor(Color.BLACK)
            setPadding(0, 0, 0, 12)
        }
        val subtitle = TextView(this).apply {
            text = "Same v3 engine + records every frame to Downloads/pong_bot_log_*.csv when you tap PAUSE or X."
            textSize = 14f
            setTextColor(Color.DKGRAY)
            setPadding(0, 0, 0, 32)
        }

        tvAccStatus = TextView(this).apply {
            textSize = 15f
            setPadding(0, 12, 0, 8)
        }
        val btnAcc = Button(this).apply {
            text = "Step 1: Enable Accessibility (Pong Bot)"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        tvOverlayStatus = TextView(this).apply {
            textSize = 15f
            setPadding(0, 28, 0, 8)
        }
        val btnOverlay = Button(this).apply {
            text = "Step 2: Allow Floating Overlay"
            setOnClickListener {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            }
        }

        val hint = TextView(this).apply {
            text = "How to record: Tap START, play 1-3 runs until it dies around 45-58, then tap PAUSE. Your CSV saves automatically to My Files > Downloads."
            textSize = 13f
            setTextColor(Color.DKGRAY)
            setPadding(0, 24, 0, 20)
        }

        btnLaunch = Button(this).apply {
            text = "Step 3: Launch Floating Bot"
            textSize = 16f
            setOnClickListener { launchBot() }
        }

        tvLastLog = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#1565C0"))
            setPadding(0, 28, 0, 12)
        }

        root.addView(title)
        root.addView(subtitle)
        root.addView(tvAccStatus)
        root.addView(btnAcc)
        root.addView(tvOverlayStatus)
        root.addView(btnOverlay)
        root.addView(hint)
        root.addView(btnLaunch)
        root.addView(tvLastLog)

        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        refreshStatuses()
    }

    private fun refreshStatuses() {
        val accOk = PongAccessibilityService.instance != null
        val ovOk = Settings.canDrawOverlays(this)

        tvAccStatus.text = if (accOk) "✓ Step 1: Accessibility ON" else "✗ Step 1: Accessibility OFF"
        tvAccStatus.setTextColor(if (accOk) Color.parseColor("#2E7D32") else Color.parseColor("#C62828"))

        tvOverlayStatus.text = if (ovOk) "✓ Step 2: Floating Overlay ON" else "✗ Step 2: Floating Overlay OFF"
        tvOverlayStatus.setTextColor(if (ovOk) Color.parseColor("#2E7D32") else Color.parseColor("#C62828"))

        val lastLog = getSharedPreferences(BotForegroundService.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(BotForegroundService.KEY_LAST_LOG, null)
        tvLastLog.text = if (lastLog != null) "Last saved log:\n$lastLog" else "No log saved yet."
    }

    private fun launchBot() {
        if (PongAccessibilityService.instance == null) {
            Toast.makeText(this, "Turn ON Accessibility (Step 1) first!", Toast.LENGTH_LONG).show()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Allow Floating Overlay (Step 2) first!", Toast.LENGTH_LONG).show()
            return
        }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION)
    }

    @Deprecated("Uses standard Activity result for zero external dependencies")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_MEDIA_PROJECTION && resultCode == RESULT_OK && data != null) {
            val svc = Intent(this, BotForegroundService::class.java).apply {
                putExtra(BotForegroundService.EXTRA_RESULT_CODE, resultCode)
                putExtra(BotForegroundService.EXTRA_RESULT_DATA, data)
            }
            startForegroundService(svc)
            moveTaskToBack(true)
        }
    }
}
