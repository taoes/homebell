package com.homebell.mobile.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.homebell.core.config.AppSettings
import com.homebell.mobile.MainActivity
import com.homebell.mobile.R
import com.homebell.mobile.call.PhoneCallManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * =======================================================
 * SignalingService — 手机端后台保活前台服务。
 *
 * 职责：
 *   1. 常驻前台通知（LOW 静默），保证进程不被系统/ROM 轻易回收，
 *      使 TV 随时能从后台呼叫到手机
 *   2. 持有进程内共享 SignalingClient（与 MainActivity 同一条连接）
 *   3. attach PhoneCallManager — 来电调度不依赖任何 Activity
 *   4. START_STICKY + 5 秒健康检查重连
 *
 * 与 TV 端不同：TV 空闲时不进前台（靠 ADB/WorkManager 兜底），
 * 手机必须持续在线才能收到来电，所以这里采用常驻前台通知方案。
 * =======================================================
 */
class SignalingService : Service() {

    private val tag = "PhoneSignalingService"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    companion object {
        private const val CHANNEL_ID = "homebell_keep_alive"
        private const val NOTIFICATION_ID = 1001

        fun start(context: Context) {
            val intent = Intent(context, SignalingService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (t: Throwable) {
                Log.w("SignalingService", "start 失败: ${t.message}")
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, SignalingService::class.java))
        }
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(tag, "onCreate — 进入前台 + attach PhoneCallManager")
        startForeground(NOTIFICATION_ID, buildNotification())
        // 来电 / 信令处理全部由 PhoneCallManager 承担（进程内单例）
        PhoneCallManager.attach(this)
    }

    private var healthJob: kotlinx.coroutines.Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        PhoneCallManager.attach(this)
        // 每 5 秒健康检查：连接断开则重连（与首页约定一致）
        healthJob?.cancel()
        healthJob = scope.launch {
            while (isActive) {
                delay(5_000)
                PhoneCallManager.ensureConnected()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            nm.getNotificationChannel(CHANNEL_ID) == null
        ) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "后台运行", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val tap = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("HomeBell 正在后台运行")
            .setContentText("保持在线，随时接听 TV 来电")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(tap)
            .build()
    }
}
