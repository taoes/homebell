package com.homebell.mobile.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.homebell.core.config.AppSettings

/**
 * BootReceiver — 开机自启保活服务（需用户在系统设置允许自启动才生效）。
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "PhoneBootReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!AppSettings.isKeepAliveEnabled(context)) {
            Log.i(TAG, "后台保活已关闭 — 跳过开机自启")
            return
        }
        Log.i(TAG, "BOOT_COMPLETED → 启动保活服务")
        SignalingService.start(context)
    }
}
