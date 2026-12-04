package com.homebell.tv.ui

import android.os.Bundle
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import com.homebell.core.state.CallEvent
import com.homebell.core.state.CallStateMachine

/**
 * IncomingCallDialog — Leanback dialog for TV incoming call ringing.
 *
 * User interaction (via TV remote):
 *   - OK / ENTER → ACCEPT the call → stateMachine.onEvent(Accept) → CONNECTED
 *   - Any other key → REJECT → stateMachine.onEvent(Reject) → IDLE
 *   - If user doesn't answer in 30s → timeout → auto reject (WakeLock timeout too)
 *
 * Leanback implementation uses GuidedStepSupportFragment for consistent TV look.
 *
 * =======================================================
 *
 * Entry conditions (all true before this dialog is shown):
 *   1. SignalingClient.received RING message from server
 *   2. stateMachine.state → RINGING
 *   3. WakeLock acquired for ringing (30s timeout)
 *   4. SignalingService started foreground
 *   5. PiP entered (if FeatureFlags.PIP_ENABLED and SDK supports it)
 *
 * Exit conditions:
 *   - User OK → ACCEPT → hangup WakeLock (extended to call duration) → CONNECTED
 *   - User REJECT → send REJECT via SignalingClient → release WakeLock → IDLE
 *   - 30s timeout → send HANGUP → release WakeLock → IDLE
 * =======================================================
 */
class IncomingCallDialog : AppCompatActivity() {

    private val tag = "IncomingCallDialog"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i(tag, "onCreate() — show ringing dialog")

        // TODO: Inflate Leanback dialog layout with two buttons:
        //   "Answer" (OK key) → send ACCEPT
        //   "Decline"  → send REJECT
        // Also start 30s countdown timer → auto reject on timeout
    }
}
