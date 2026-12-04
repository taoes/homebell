package com.homebell.tv

import android.content.Context
import android.os.PowerManager
import android.util.Log

/**
 * =======================================================
 * WakeLockManager — managed WakeLock for TV call phases.
 *
 * WAKELOCK RULES (STRICTLY ENFORCED):
 *
 *   ┌───────────────────────────────────────────────────────┐
 *   │  RINGING  → PARTIAL_WAKE_LOCK, 30s timeout            │
 *   │  CALL     → PARTIAL_WAKE_LOCK, explicit release on hangup│
 *   │  IDLE     → NO WakeLock, EVER                        │
 *   │  ERROR    → Release immediately                        │
 *   └───────────────────────────────────────────────────────┘
 *
 * WHY STRICT?
 *   - WakeLock drains battery fast — TV should sleep when not in use
 *   - PARTIAL_WAKE_LOCK ≠ CPU_ONLY — keeps CPU alive while display can sleep
 *   - TIME_OUT is MANDATORY for ringing (if user doesn't answer, release)
 *   - NEVER leave WakeLock in idle state — that's a battery killer
 *
 * PITFALLS:
 *   - Android 13+ requires POST_NOTIFICATIONS for some WakeLock types
 *   - Doze mode (Android M+) may delay WakeLock acquire —
 *     use PowerManager.isIgnoringBatteryOptimizations() check
 *   - Newer TV ROMs (Xiaomi/Hisense) aggressively kill apps holding WakeLock
 *     without matching foreground service — we pair WakeLock with foreground
 *     during RINGING/CALL phases
 * =======================================================
 */
class WakeLockManager(private val context: Context) {

    private val tag = "WakeLockManager"

    private var wakeLock: PowerManager.WakeLock? = null
    private var isHeld = false
    private var heldForPhase: String? = null

    // Max time to hold WakeLock for ringing (defensive timeout)
    private val RINGING_TIMEOUT_MS = 30_000L  // 30 seconds

    /**
     * Acquire for RINGING phase — auto-timeout.
     * User doesn't answer → WakeLock releases after 30s → TV can sleep.
     */
    fun acquireForRinging() {
        acquire("RINGING", RINGING_TIMEOUT_MS)
    }

    /**
     * Acquire for active CALL — no timeout, explicit release required.
     */
    fun acquireForCall() {
        acquire("CALL", timeoutMs = null)
    }

    /** Release WakeLock (called on HANGUP or ERROR). */
    fun release() {
        if (!isHeld) {
            Log.d(tag, "release() — not held, skip")
            return
        }
        try {
            wakeLock?.let {
                if (it.isHeld) it.release()
            }
            wakeLock = null
            isHeld = false
            Log.i(tag, "release() — WakeLock released (was for $heldForPhase)")
        } catch (e: Exception) {
            Log.w(tag, "release() exception (ignored): ${e.message}")
        }
        heldForPhase = null
    }

    fun isHeld(): Boolean = isHeld

    // ==================== Internal ====================

    private fun acquire(phase: String, timeoutMs: Long?) {
        if (isHeld) {
            Log.d(tag, "acquire($phase) — already held for $heldForPhase, skip")
            return
        }

        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val lock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "HomeBell:$phase"
            )
            lock.setReferenceCounted(false)  // We manage lifecycle manually

            if (timeoutMs != null) {
                lock.acquire(timeoutMs)
                Log.i(tag, "acquire($phase) — WakeLock with ${timeoutMs}ms timeout")
            } else {
                lock.acquire()
                Log.i(tag, "acquire($phase) — WakeLock (no timeout, explicit release required)")
            }

            wakeLock = lock
            isHeld = true
            heldForPhase = phase
        } catch (e: Exception) {
            Log.w(tag, "acquire($phase) failed (OEM may block): ${e.message}")
        }
    }
}
