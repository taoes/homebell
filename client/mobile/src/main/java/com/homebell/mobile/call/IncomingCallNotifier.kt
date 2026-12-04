package com.homebell.mobile.call

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.RingtoneManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import com.homebell.mobile.R
import com.homebell.mobile.ui.IncomingCallActivity

/**
 * IncomingCallNotifier — 后台来电的全屏通知。
 *
 * App 在后台 / 息屏时无法直接启动 Activity（Android 10+ 限制），
 * 通过 IMPORTANCE_HIGH + setFullScreenIntent 的通知拉起来电界面：
 *   - 息屏：全屏界面直接点亮显示（需 USE_FULL_SCREEN_INTENT 权限）
 *   - 亮屏：顶部 heads-up 横幅，点击展开来电界面
 */
object IncomingCallNotifier {

    private const val TAG = "IncomingCallNotifier"
    private const val CHANNEL_ID = "homebell_incoming_call"
    private const val NOTIFICATION_ID = 1002

    fun show(context: Context) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            ensureChannel(nm)

            val fullScreen = PendingIntent.getActivity(
                context, 0,
                Intent(context, IncomingCallActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("TV 来电")
                .setContentText("HomeBell 电视正在呼叫你")
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setOngoing(true)
                .setAutoCancel(false)
                .setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))
                .setFullScreenIntent(fullScreen, true)
                .setContentIntent(fullScreen)
                .build()

            nm.notify(NOTIFICATION_ID, notification)
            Log.i(TAG, "来电通知已发出")
        } catch (t: Throwable) {
            Log.w(TAG, "来电通知失败: ${t.message}")
        }
    }

    fun dismiss(context: Context?) {
        context ?: return
        try {
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .cancel(NOTIFICATION_ID)
        } catch (_: Throwable) {}
    }

    private fun ensureChannel(nm: NotificationManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "来电提醒",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "TV 来电时全屏提醒"
            setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE), null)
            enableVibration(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(channel)
    }
}
