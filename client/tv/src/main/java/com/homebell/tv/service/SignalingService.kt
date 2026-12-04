package com.homebell.tv.service

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import com.homebell.core.config.AppSettings
import com.homebell.core.config.FeatureFlags
import com.homebell.core.signaling.ConnectionState
import com.homebell.core.signaling.SignalingClient
import com.homebell.core.signaling.SignalingMessage
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest

/**
 * =======================================================
 * SignalingService — TV's WebSocket long-connection daemon.
 *
 * LIFECYCLE MODEL (annotated — READ THIS CAREFULLY):
 *
 *   ┌─────────────────────────────────────────────────────────┐
 *   │  SignalingService (non-foreground)                      │
 *   │  ├── connect() on boot / device awake / network change  │
 *   │  ├── 20s heartbeat loop                                  │
 *   │  ├── exponential backoff auto-reconnect                 │
 *   │  │                                                       │
 *   │  ├── IDLE phase:  NOT foreground service (battery+ROM)  │
 *   │  ├── RINGING/CALL: startForeground() (long-running)     │
 *   │  ├── HANGUP:     stopForeground() immediately           │
 *   │  └── NetworkMonitor → onNetworkChanged() → reset+reconnect│
 *   └─────────────────────────────────────────────────────────┘
 *
 * ==== KEY BOUNDARY (MUST KNOW THESE LIMITATIONS) ====
 *
 * 1. Service CANNOT stay alive forever on Android TV:
 *    - Doze/Deep sleep → system kills all services including foreground
 *    - Memory pressure → LMK kills lowest-priority processes
 *    - OEM ROMs (Xiaomi/Hisense/MicroMax) aggressively kill background services
 *    → RECOVERY PATH: BOOT_COMPLETED + WorkManager + ADB broadcast revive
 *
 * 2. IDLE phase = NO foreground service:
 *    Why? Because Android 12+ strict foreground service launch restrictions,
 *    and many TV ROMs block persistent foreground services outright.
 *    We trade some uptime for compatibility.
 *
 * 3. CALL/RINGING phase = foreground service enabled:
 *    Only here we startForeground() with a persistent notification.
 *    Video call implies user is actively using the device, so battery drain
 *    is acceptable and the notification provides useful context.
 *
 * 4. ReviveBroadcastReceiver (external ADB wake) ONLY does reconnect:
 *    No Activity launch, no UI pop, no WakeLock.
 *    Just restores signaling channel so the next call can come through.
 *
 * 5. WakeLock = ONLY during ringing + call, NEVER during idle:
 *    See WakeLockManager.kt for enforcement.
 *
 * =======================================================
 */
class SignalingService : Service() {

    private val tag = "SignalingService"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var signalingClient: SignalingClient

    // Connection state observer → transitions foreground/background
    private var stateJob: Job? = null

    companion object {
        private const val CHANNEL_ID = "homebell_signaling"
        private const val NOTIFICATION_ID = 1001

        // Start this service (called from Receivers, Activities)
        fun start(context: android.content.Context) {
            val intent = Intent(context, SignalingService::class.java)
            context.startService(intent)
        }

        fun startReconnect(context: android.content.Context) {
            start(context)
        }

        fun stop(context: android.content.Context) {
            val intent = Intent(context, SignalingService::class.java)
            context.stopService(intent)
        }
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(tag, "onCreate() — initializing SignalingClient")

        // 与 MainActivity 共用同一条 WebSocket
        signalingClient = SignalingClient.getOrCreate(
            deviceId = FeatureFlags.DEVICE_ID_TV,
            url = AppSettings.getSignalingUrl(this)
        )

        // Watch connection state → manage foreground service transition
        stateJob = scope.launch {
            signalingClient.connectionState.collectLatest { state ->
                Log.d(tag, "Connection state → $state")
                when (state) {
                    ConnectionState.CONNECTED -> {
                        // Connected = idle by default (no incoming call yet)
                        // Don't start foreground here — wait for RINGING/CALL state
                    }
                    ConnectionState.RECONNECTING -> {
                        // Background reconnect — don't foreground
                    }
                    ConnectionState.DISCONNECTED,
                    ConnectionState.FAILED -> {
                        stopForegroundCompat()
                    }
                    else -> { /* no-op */ }
                }
            }
        }

        // Also watch incoming messages → detect RINGING/HANGUP for foreground toggle
        scope.launch {
            signalingClient.incomingMessages.collectLatest { msg ->
                when (msg.type) {
                    com.homebell.core.signaling.MessageType.RING -> {
                        // Incoming call → start foreground service for reliability
                        Log.i(tag, "RING received → entering ringing mode")
                        enterForeground("Incoming call...")
                    }
                    com.homebell.core.signaling.MessageType.HANGUP -> {
                        Log.i(tag, "HANGUP received → exit foreground, back to idle")
                        stopForegroundCompat()
                    }
                    else -> { /* other message types handled by Activity/state machine */ }
                }
            }
        }

        // Auto-connect on service start
        signalingClient.connect()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(tag, "onStartCommand()")
        // If service was killed by system, onStartCommand will be called again
        // We auto-connect in onCreate() which runs every time service is recreated
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        Log.i(tag, "onDestroy() — shutting down")
        stateJob?.cancel()
        // 不关闭共享客户端——它由进程持有，Activity 仍在用；下次启动会复用。
        scope.cancel()
        super.onDestroy()
    }

    // ==================== Foreground Service Management ====================

    /**
     * Start foreground service — ONLY called during RINGING / CONNECTED call.
     * Never during IDLE (battery + ROM compatibility).
     *
     * Android O+ requires a notification channel before starting foreground.
     */
    private fun enterForeground(content: String) {
        if (!FeatureFlags.FOREGROUND_SERVICE_ON_IDLE) {
            // If idle foreground is disabled, still allow ringing/call foreground
            // because user is actively engaged
        }
        try {
            val notification = buildNotification(content)
            startForeground(NOTIFICATION_ID, notification)
            Log.d(tag, "Foreground service started")
        } catch (e: Exception) {
            Log.w(tag, "startForeground failed (some TV ROMs block this): ${e.message}")
        }
    }

    /** Stop foreground but keep service running. */
    private fun stopForegroundCompat() {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
            Log.d(tag, "Foreground stopped")
        } catch (e: Exception) {
            Log.w(tag, "stopForeground failed: ${e.message}")
        }
    }

    private fun buildNotification(content: String): android.app.Notification {
        // Minimal notification — just a persistent indicator
        val builder = android.app.Notification.Builder(this)
            .setContentTitle("HomeBell")
            .setContentText(content)
            .setOngoing(true)
            .setSmallIcon(android.R.drawable.ic_menu_call)
            .setPriority(android.app.Notification.PRIORITY_LOW)

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val nm = getSystemService(android.content.Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            val channel = android.app.NotificationChannel(
                CHANNEL_ID,
                "HomeBell Signaling",
                android.app.NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
            builder.setChannelId(CHANNEL_ID)
        }
        return builder.build()
    }

    // ==================== Public helpers for external components ====================

    fun getSignalingClient() = signalingClient

    /** Called by NetworkMonitor when network changes — reset backoff + reconnect. */
    fun onNetworkChanged() {
        Log.i(tag, "Network changed → reset backoff + reconnect")
        signalingClient.onNetworkChanged()
    }

    /** Called by ReviveBroadcastReceiver → reconnect if disconnected. */
    fun ensureConnected() {
        if (!SignalingClient.isConnected()) {
            Log.i(tag, "ensureConnected() → reconnecting")
            signalingClient.ensureConnected()
        } else {
            Log.d(tag, "ensureConnected() → already connected")
        }
    }
}
