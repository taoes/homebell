package com.homebell.tv

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import android.util.Rational
import com.homebell.core.config.FeatureFlags

/**
 * =======================================================
 * PipController — Picture-in-Picture for Android TV.
 *
 * Why PiP on TV?
 *   PiP lifts the video call window above other TV content.
 *   This makes the call resilient to accidental presses of
 *   HOME/BACK/remote buttons that would normally kill the Activity.
 *   It ALSO increases process priority, helping keep SignalingService alive.
 *
 * FEATURE TOGGLE:
 *   FeatureFlags.PIP_ENABLED → master switch
 *   If disabled, all methods are no-ops
 *
 * SDK GUARD:
 *   Android O (API 26) = first PiP for apps.
 *   Devices < O → skip ALL PiP logic, don't crash.
 *
 * ENTRY/EXIT POINTS:
 *   - ENTER:  on RINGING or CONNECTED (Activity forwards state)
 *   - EXIT:   on HANGUP or IDLE
 *   - ALSO:   on user pressing HOME (onUserLeaveHint → auto-enter PiP on CONNECTED)
 *
 * =======================================================
 */
object PipController {

    private val tag = "PipController"

    /** Can this device use PiP at all? (SDK + hardware check) */
    fun isAvailable(context: android.content.Context): Boolean {
        if (!FeatureFlags.PIP_ENABLED) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            Log.d(tag, "PiP not available (SDK=${Build.VERSION.SDK_INT} < O)")
            return false
        }
        val pm = context.packageManager
        val hasFeature = pm.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        if (!hasFeature) {
            Log.d(tag, "PiP not available (device has no FEATURE_PICTURE_IN_PICTURE)")
        }
        return hasFeature
    }

    /** Enter PiP mode. Call when entering RINGING or CONNECTED state. */
    fun enter(activity: Activity) {
        if (!isAvailable(activity)) return

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                // PiP window aspect ratio — match video (landscape 16:9)
                val params = PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(16, 9))
                    .build()

                val entered = activity.enterPictureInPictureMode(params)
                Log.i(tag, "enterPictureInPictureMode → $entered")
            }
        } catch (e: Exception) {
            Log.w(tag, "enterPiP failed (some TV ROMs block this): ${e.message}")
        }
    }

    /** Exit PiP. Called on HANGUP or returning to app normally. */
    fun exit(activity: Activity) {
        if (!isAvailable(activity)) return
        try {
            // Just resizing the Activity causes it to exit PiP
            // No explicit "exit PiP" API — the system handles it
            Log.d(tag, "exitPiP — Activity resize will handle this")
        } catch (e: Exception) {
            Log.w(tag, "exitPiP failed: ${e.message}")
        }
    }

    /** Called from Activity.onUserLeaveHint() — user pressed HOME. */
    fun onUserLeaveHint(activity: Activity, currentState: String /* CallState string */) {
        // Only auto-enter PiP if we're in an active call
        val callActive = currentState == "RINGING" || currentState == "CONNECTED"
        if (callActive && isAvailable(activity)) {
            enter(activity)
        }
    }
}
