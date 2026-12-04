package com.homebell.tv.service

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * =======================================================
 * WorkManagerGuardian — periodic TV process resurrection fallback.
 *
 * ┌─────────────────────────────────────────────────────────┐
 * │ ⚠️  IMPORTANT: THIS IS A FALLBACK, NOT A RELIABLE CHANNEL│
 * │                                                         │
 * │ WorkManager has MINIMUM PERIOD = 15 MINUTES.            │
 * │ Even with that, timing is approximate — system schedules│
 * │ it opportunistically, not at exact intervals.           │
 * │                                                         │
 * │ THIS IS NOT FOR REAL-TIME SIGNALING.                    │
 * │ It's a safety net to catch "process got killed, no      │
 * │ heartbeat for 30+ minutes, nobody knows why" scenarios. │
 * │                                                         │
 * │ REAL-TIME path:                                         │
 * │   SignalingService 20s heartbeat + auto-reconnect       │
 * │   + ReviveBroadcastReceiver (ADB external wake)        │
 * │                                                         │
 * │ This guardian only handles the edge case where:         │
 * │   - Service was killed                                  │
 * │   - BOOT_COMPLETED was suppressed by OEM                │
 * │   - No network change event fired                       │
 * │   - ADB revive hasn't fired either                      │
 * │   → 15 minutes pass → WorkManager fires → we restart   │
 * └─────────────────────────────────────────────────────────┘
 *
 * =======================================================
 *
 * Behavior:
 *   1. Check if SignalingService is alive and WS connected
 *   2. If dead → restart SignalingService (which auto-connects)
 *   3. Log everything — diagnostics is the primary value here
 *
 * Execution:
 *   - Register this work once (in BootReceiver or MainActivity.onCreate)
 *   - PeriodicWorkRequest with 15-minute repeat interval (WorkManager minimum)
 *
 * =======================================================
 */
class WorkManagerGuardian(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    private val tag = "WorkManagerGuardian"

    override suspend fun doWork(): Result {
        Log.i(tag, "[GUARDIAN] Running periodic check")

        return try {
            val wsConnected = com.homebell.core.signaling.SignalingClient.isConnected()
            Log.i(tag, "[GUARDIAN] WS connected=$wsConnected")

            if (!wsConnected) {
                Log.i(tag, "[GUARDIAN] Signaling not connected → restarting service")
                SignalingService.start(applicationContext)
            } else {
                Log.d(tag, "[GUARDIAN] Signaling OK — no action needed")
            }

            Result.success()
        } catch (e: Exception) {
            Log.w(tag, "[GUARDIAN] Exception: ${e.message}")
            Result.retry()  // Retry next cycle — WorkManager will respect backoff
        }
    }

    companion object {
        const val WORK_NAME = "homebell-signaling-guardian"
        const val REPEAT_INTERVAL_MINUTES = 15L  // WorkManager minimum

        /**
         * Schedule periodic guardian.
         * Safe to call multiple times — ExistingPeriodicWorkPolicy.KEEP means
         * it won't reschedule if already registered.
         */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<WorkManagerGuardian>(
                REPEAT_INTERVAL_MINUTES, TimeUnit.MINUTES
            ).build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,  // Don't override existing schedule
                request
            )

            Log.i("WorkManagerGuardian", "Scheduled periodic work every ${REPEAT_INTERVAL_MINUTES}min")
        }

        /** Manual trigger (for debugging: adb shell am broadcast → then force this to run). */
        fun runNow(context: Context) {
            val request = androidx.work.OneTimeWorkRequestBuilder<WorkManagerGuardian>().build()
            WorkManager.getInstance(context).enqueue(request)
        }
    }
}
