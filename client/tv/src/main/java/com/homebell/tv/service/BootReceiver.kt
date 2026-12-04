package com.homebell.tv.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * =======================================================
 * BootReceiver — Start SignalingService after device boot.
 *
 * ┌─────────────────────────────────────────────────────────┐
 * │ ⚠️ ⚠️ ⚠️  THIS IS NOT A GUARANTEED BOOT MECHANISM      │
 * │                                                         │
 * │ Many Android TV OEMs INTERCEPT or SUPPRESS              │
 * │ BOOT_COMPLETED broadcasts to speed up boot and reduce   │
 * │ battery drain. This receiver MAY NOT WORK on:           │
 * │   - Xiaomi TV (Mi TV) — intercepts BOOT_COMPLETED       │
 * │   - Hisense Vidaa OS — aggressive background killing    │
 * │   - TCL TV — requires user to "Auto-start" apps manually│
 * │   - Philips Saphi OS — very restrictive                 │
 * │                                                         │
 * │ ACCEPTED BOUNDARY:                                      │
 * │   This receiver is a BEST-EFFORT. For reliable boot     │
 * │   startup, the user must also:                          │
 * │   1. Enable "Auto-start" or "Background keep-alive"     │
 * │      in TV settings (if available)                       │
 * │   2. Use WorkManagerGuardian periodic polling (fallback)│
 * │   3. Accept that manual app open may be needed          │
 * │                                                         │
 * │ DO NOT rely on this as the primary startup path.        │
 * └─────────────────────────────────────────────────────────┘
 *
 * =======================================================
 */
class BootReceiver : BroadcastReceiver() {

    private val tag = "BootReceiver"

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        Log.i(tag, "BOOT_COMPLETED received → starting SignalingService (best-effort)")

        try {
            SignalingService.start(context)
        } catch (e: Exception) {
            // Some OEMs throw SecurityException when starting service from BOOT_COMPLETED
            Log.w(tag, "Failed to start service from BOOT_COMPLETED (OEM may block): ${e.message}")
        }
    }
}
