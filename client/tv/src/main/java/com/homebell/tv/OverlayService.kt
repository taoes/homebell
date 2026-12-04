package com.homebell.tv

import android.app.Service
import android.content.Intent
import android.graphics.PixelFormat
import android.os.IBinder
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import com.homebell.core.config.FeatureFlags
import com.homebell.core.signaling.SignalingClient

/**
 * =======================================================
 * OverlayService — DEBUG-ONLY transparent floating indicator.
 *
 * ┌─────────────────────────────────────────────────────────┐
 * │ ⚠️  THIS IS NOT A PROCESS KEEPALIVE MECHANISM!          │
 * │                                                         │
 * │ Floating window =/= process survives.                    │
 * │ This ONLY provides a visual indicator for debugging:     │
 * │   - Show WS connection state                              │
 * │   - Show heartbeat timestamp                              │
 * │   - Diagnose why SignalingService died                   │
 * │                                                         │
 * │ Enable via FeatureFlags.OVERLAY_ENABLED (default OFF)   │
 * │ Requires SYSTEM_ALERT_WINDOW permission                  │
 * │ (must be granted manually via adb on Android TV)         │
 * └─────────────────────────────────────────────────────────┘
 *
 * PITFALLS:
 *   - SYSTEM_ALERT_WINDOW needs adb grant:
 *     adb shell pm grant com.homebell.tv android.permission.SYSTEM_ALERT_WINDOW
 *   - On Android 10+, type=APPLICATION_OVERLAY required
 *   - Many TV ROMs force-close overlays during OTA or deep sleep
 *   - Battery impact: minimal, one tiny overlay TextView
 *
 * =======================================================
 */
class OverlayService : Service() {

    private val tag = "OverlayService"
    private var windowManager: WindowManager? = null
    private var overlayView: TextView? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (!FeatureFlags.OVERLAY_ENABLED) {
            Log.d(tag, "OVERLAY_ENABLED=false → skipping")
            stopSelf()
            return
        }

        Log.i(tag, "Creating overlay window")
        try {
            createOverlay()
        } catch (e: Exception) {
            Log.w(tag, "Failed to create overlay (missing permission?): ${e.message}")
            stopSelf()
            return
        }

        // Periodic heartbeat indicator update
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val runnable = object : Runnable {
            override fun run() {
                val connected = SignalingClient.isConnected()
                val text = if (connected) "● WS ONLINE" else "○ WS OFFLINE"
                overlayView?.text = text
                handler.postDelayed(this, 2000L)
            }
        }
        handler.post(runnable)
    }

    override fun onDestroy() {
        Log.i(tag, "Removing overlay window")
        try {
            overlayView?.let { windowManager?.removeView(it) }
        } catch (e: Exception) { /* ignore */ }
        overlayView = null
        windowManager = null
        super.onDestroy()
    }

    private fun createOverlay() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        val view = TextView(this).apply {
            text = "● WS STARTING..."
            textSize = 10f
            setTextColor(android.graphics.Color.GREEN)
            setBackgroundColor(android.graphics.Color.argb(120, 0, 0, 0))
            setPadding(8, 4, 8, 4)
        }

        val type = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 20
            y = 100
        }

        windowManager?.addView(view, params)
        overlayView = view
    }
}
