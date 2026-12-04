package com.homebell.mobile.ui

import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.homebell.core.state.CallState
import com.homebell.mobile.call.PhoneCallManager
import com.homebell.mobile.databinding.ActivityIncomingCallBinding
import kotlinx.coroutines.launch

/**
 * IncomingCallActivity — TV 来电界面（手动接听）。
 *
 * 行为：
 *   - 亮屏 + 解锁显示（息屏时被全屏通知拉起）
 *   - 持续响铃 + 振动，30 秒无人接听自动拒绝
 *   - 接听 → PhoneCallManager.acceptIncoming()（状态转 CONNECTED 后自动进通话界面）
 *   - 拒绝 → rejectIncoming()
 *   - 对端取消/挂断（状态离开 RINGING）→ 本界面自动关闭
 */
class IncomingCallActivity : AppCompatActivity() {

    private lateinit var binding: ActivityIncomingCallBinding
    private var ringtone: Ringtone? = null
    private val handler = Handler(Looper.getMainLooper())

    private val timeoutRunnable = Runnable {
        if (PhoneCallManager.state.value == CallState.RINGING) {
            Log.i(TAG, "来电超时未接听 → 自动拒绝")
            PhoneCallManager.rejectIncoming()
        }
    }

    companion object {
        private const val TAG = "IncomingCallActivity"
        private const val ANSWER_TIMEOUT_MS = 30_000L
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }

        binding = ActivityIncomingCallBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.acceptButton.setOnClickListener {
            stopRinging()
            PhoneCallManager.acceptIncoming()
        }
        binding.rejectButton.setOnClickListener {
            PhoneCallManager.rejectIncoming()
        }

        startRinging()
        handler.postDelayed(timeoutRunnable, ANSWER_TIMEOUT_MS)

        // 状态离开 RINGING（接听/拒绝/对端取消）→ 关闭界面
        lifecycleScope.launch {
            PhoneCallManager.state.collect { s ->
                if (s != CallState.RINGING) finishQuietly()
            }
        }
    }

    private fun startRinging() {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ringtone = RingtoneManager.getRingtone(applicationContext, uri)?.apply { play() }
        } catch (t: Throwable) {
            Log.w(TAG, "响铃失败: ${t.message}")
        }
        vibrate()
    }

    private fun vibrate() {
        try {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(VIBRATOR_SERVICE) as? Vibrator
            }
            vibrator ?: return
            val pattern = longArrayOf(0, 800, 1000)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createWaveform(pattern, 0))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(pattern, 0)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "振动失败: ${t.message}")
        }
    }

    private fun stopRinging() {
        try { ringtone?.stop() } catch (_: Throwable) {}
        ringtone = null
        try {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(VIBRATOR_SERVICE) as? Vibrator
            }
            vibrator?.cancel()
        } catch (_: Throwable) {}
    }

    private fun finishQuietly() {
        stopRinging()
        handler.removeCallbacks(timeoutRunnable)
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // 返回键 = 拒绝来电
        PhoneCallManager.rejectIncoming()
        finishQuietly()
    }

    override fun onDestroy() {
        stopRinging()
        handler.removeCallbacks(timeoutRunnable)
        super.onDestroy()
    }
}
