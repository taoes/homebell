package com.homebell.tv.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * =======================================================
 * ReviveBroadcastReceiver — ADB-triggered external wake signal.
 *
 * ┌─────────────────────────────────────────────────────────┐
 * │ ★★★  CORE REQUIREMENTS ★★★                              │
 * │                                                         │
 * │ 1. DO NOT launch any Activity                           │
 * │    → NO startActivity() anywhere in this receiver       │
 * │    → User should NOT see UI when TV is in use           │
 * │                                                         │
 * │ 2. DO NOT hold WakeLock here                            │
 * │    → SignalingService manages WakeLock ownership         │
 * │    → Receiver only restores signaling channel           │
 * │                                                         │
 * │ 3. ALL exceptions caught, ONLY log.warn()               │
 * │    → NEVER crash, NEVER crash the process               │
 * │    → TV deep sleep = ADB unreachable = expected          │
 * │    → Receiver must be resilient to any failure          │
 * │                                                         │
 * │ 4. Async via goAsync() + CoroutineScope                 │
 * │    → Avoid ANR on BroadcastReceiver main thread          │
 * │    → Work can outlive the receiver's onReceive() return  │
 * │                                                         │
 * └─────────────────────────────────────────────────────────┘
 *
 * =======================================================
 *
 * How the backend triggers this (from ReviveService.java):
 *   adb connect tv-ip:5555
 *   adb shell am broadcast -a "com.homebell.REVIVE_SIGNAL"
 *
 * What this receiver does:
 *   1. Checks if SignalingService is alive and WebSocket connected
 *   2. If NOT connected → starts SignalingService which auto-connects
 *   3. If already connected → does nothing
 *   4. That's it. No UI. No WakeLock. Just signaling channel restore.
 *
 * Why this is sufficient:
 *   - When TV falls into deep sleep and wakes, WebSocket is dead
 *   - Backend detects missed heartbeats → fires DeviceOfflineEvent →
 *     ReviveService runs adb broadcast → THIS receiver reconnects WS
 *   - New incoming calls can then flow through normally
 *   - If TV is so deep-slept that ADB itself can't reach it → accept boundary
 *
 * =======================================================
 */
class ReviveBroadcastReceiver : BroadcastReceiver() {

    private val tag = "ReviveReceiver"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    companion object {
        const val ACTION = "com.homebell.REVIVE_SIGNAL"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return

        val pendingResult = goAsync()  // ← critical: lets us do async work after onReceive returns

        scope.launch {
            try {
                Log.i(tag, "[REVIVE] Received external wake broadcast")

                // ==== ONLY do channel restore — NO Activity launch, NO WakeLock ====

                val serviceAlive = isSignalingServiceAlive(context)
                val wsConnected = com.homebell.core.signaling.SignalingClient.isConnected()

                Log.d(tag, "[REVIVE] serviceAlive=$serviceAlive wsConnected=$wsConnected")

                if (!serviceAlive || !wsConnected) {
                    Log.i(tag, "[REVIVE] Starting/restoring SignalingService to reconnect WebSocket")
                    SignalingService.start(context)
                } else {
                    Log.i(tag, "[REVIVE] Already online — no action needed")
                }

                // ★★★ Absolutely NO startActivity() here ★★★
                // ★★★ Absolutely NO PowerManager.WakeLock.acquire() here ★★★
                // SignalingService handles its own lifecycle correctly

            } catch (e: Exception) {
                // ★ Catch ALL exceptions — this receiver MUST NEVER crash
                // TV deep sleep + OEM quirks can cause unexpected failures
                Log.w(tag, "[REVIVE] Exception (ignored — must not crash): ${e.message}")
                // Don't rethrow, don't try to recover further
            } finally {
                pendingResult.finish()  // ← must call this when async work is done
            }
        }
    }

    /**
     * Check if SignalingService is currently running.
     * Uses ActivityManager + getRunningServices — deprecated but still functional
     * for our 2-person system (we know exact service class).
     */
    @Suppress("DEPRECATION")
    private fun isSignalingServiceAlive(context: Context): Boolean {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            am.getRunningServices(Int.MAX_VALUE).any { it.service.className == SignalingService::class.java.name }
        } catch (e: Exception) {
            Log.w(tag, "isSignalingServiceAlive check failed: ${e.message}")
            false  // Assume not alive → safer to try starting it
        }
    }
}
