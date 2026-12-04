package com.homebell.tv

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import androidx.lifecycle.lifecycleScope
import com.homebell.core.config.FeatureFlags
import com.homebell.core.signaling.SignalingClient
import com.homebell.core.webrtc.CallMediaSession
import com.homebell.tv.databinding.ActivityCallBinding
import kotlinx.coroutines.launch
import org.webrtc.RendererCommon

/**
 * CallActivity — TV 端通话中界面。
 *
 * 借鉴经验（1344103/833113）：
 * 1. 全屏切换只改 ConstraintLayout.LayoutParams + bringToFront，不搬 View
 * 2. SurfaceView 生命周期：SurfaceHolder.Callback 只注册一次
 * 3. 无摄像头占位 Surface 独立控制 visibility — 纯音频通话正常
 * 4. 遥控器 OK → focusable 层触发 toggleFullscreen
 *
 * UVC 摄像头接入：通过 UvcCameraSource（已在 :camera 模块）在 SurfaceHolder.Callback.surfaceCreated
 * 时把 surface 传给 UvcCameraSource.startPreview(surface)。
 *
 * 远程视频：后续接 mediasoup ConsumerTransport → transport.consume → track.addSink(Surface)。
 * MVP 阶段远程 SurfaceView 保持 GONE（远程占位或 SurfaceView 空转）。
 */
class CallActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCallBinding

    private var currentFullscreen = FullscreenTarget.REMOTE
    private var callStartMs = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val durationRunnable = object : Runnable {
        override fun run() {
            val elapsed = (System.currentTimeMillis() - callStartMs) / 1000
            val mm = (elapsed / 60).toString().padStart(2, '0')
            val ss = (elapsed % 60).toString().padStart(2, '0')
            binding.callDuration.text = "$mm:$ss"
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
        )

        binding = ActivityCallBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val remoteCameraOk = intent.getBooleanExtra(EXTRA_REMOTE_CAMERA_AVAILABLE, true)
        val localCameraOk  = intent.getBooleanExtra(EXTRA_LOCAL_CAMERA_AVAILABLE, true)
        val peerName = intent.getStringExtra(EXTRA_PEER_NAME) ?: "手机"

        binding.callStateLabel.text = peerName

        applyCameraAvailability(localCameraOk, remoteCameraOk)

        // 对端画面是否存在以真实视频轨道为准 —— 先显示占位，收到轨道再切换到视频
        binding.remoteSurface.visibility = View.VISIBLE
        binding.remoteNoCameraPlaceholder.visibility = View.VISIBLE

        // WebRTC 远端渲染器（本地 UVC 小窗保持 SurfaceView，需压在远端全屏之上）
        binding.remoteSurface.init(CallMediaSession.eglContext)
        binding.remoteSurface.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        binding.remoteSurface.setMirror(false)
        CallMediaSession.attachRenderers(null, binding.remoteSurface)

        // 远端视频轨道到达后隐藏占位
        lifecycleScope.launch {
            CallMediaSession.remoteVideoAvailable.collect { available ->
                if (available) {
                    binding.remoteNoCameraPlaceholder.visibility = View.GONE
                    binding.remoteSurface.visibility = View.VISIBLE
                }
            }
        }

        // focusable 层 → 遥控器 OK → toggle
        binding.remoteFocusable.setOnClickListener { toggleFullscreen(FullscreenTarget.REMOTE) }
        binding.localFocusable.setOnClickListener  { toggleFullscreen(FullscreenTarget.LOCAL)  }

        // 挂断
        binding.hangupButton.setOnClickListener { hangupAndFinish() }

        // 对端挂断 / 本端挂断 → 关闭通话界面
        lifecycleScope.launch {
            SignalingClient.hangupSignal.collect {
                hangupAndFinish(sendSignal = false)
            }
        }

        // UVC 本地 SurfaceView — 注册 holder callback
        binding.localSurface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                // TODO: UvcCameraSource.startPreview(holder.surface) — 接入真实 USB UVC 驱动
                // MVP 阶段只留 placeholder
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                // TODO: UvcCameraSource.stopPreview()
            }
        })

        // 默认远程全屏 + 本地小窗
        applyRemoteFullscreen()

        // 遥控器焦点默认落在远程画面；按「下」即可切到挂断按钮
        binding.remoteFocusable.requestFocus()

        callStartMs = System.currentTimeMillis()
        handler.post(durationRunnable)
    }

    private fun applyCameraAvailability(localOk: Boolean, remoteOk: Boolean) {
        // 本地 UVC 未插 → 占位
        if (localOk) {
            binding.localSurface.visibility = View.VISIBLE
            binding.localNoCameraPlaceholder.visibility = View.GONE
        } else {
            binding.localSurface.visibility = View.GONE
            binding.localNoCameraPlaceholder.visibility = View.VISIBLE
        }
        // 远程 cameraAvailable=false → 占位
        if (remoteOk) {
            binding.remoteSurface.visibility = View.VISIBLE
            binding.remoteNoCameraPlaceholder.visibility = View.GONE
        } else {
            binding.remoteSurface.visibility = View.GONE
            binding.remoteNoCameraPlaceholder.visibility = View.VISIBLE
        }
    }

    private fun toggleFullscreen(target: FullscreenTarget) {
        when (target) {
            FullscreenTarget.REMOTE -> {
                if (currentFullscreen != FullscreenTarget.REMOTE) applyRemoteFullscreen()
            }
            FullscreenTarget.LOCAL -> {
                if (currentFullscreen != FullscreenTarget.LOCAL) applyLocalFullscreen()
                else applyRemoteFullscreen() // 再按 → 恢复默认
            }
        }
    }

    /** 远程全屏 + 本地右下 PiP */
    private fun applyRemoteFullscreen() {
        currentFullscreen = FullscreenTarget.REMOTE
        val cl = binding.root

        // 远程 → match parent（顶部状态栏、底部控制栏 overlay）
        setMatchParent(cl, binding.remoteSurface, bottomAnchor = binding.callControlBar.id)
        setMatchParent(cl, binding.remoteNoCameraPlaceholder, bottomAnchor = binding.callControlBar.id)
        // 焦点层必须止于控制栏上方：否则它铺到屏幕底部，会把挂断按钮包在自身范围内，
        // D-Pad 向下「找不到下方可聚焦控件」，焦点永远切不到挂断按钮。
        setMatchParentAboveBar(cl, binding.remoteFocusable, binding.callControlBar.id)

        // 本地 → PiP 右下
        applyLocalPip()
    }

    /** 本地全屏 + 远程右下 PiP */
    private fun applyLocalFullscreen() {
        currentFullscreen = FullscreenTarget.LOCAL
        val cl = binding.root

        setMatchParent(cl, binding.localSurface, bottomAnchor = binding.callControlBar.id)
        setMatchParent(cl, binding.localNoCameraPlaceholder, bottomAnchor = binding.callControlBar.id)
        setMatchParentAboveBar(cl, binding.localFocusable, binding.callControlBar.id)

        applyRemotePip()
    }

    private fun applyLocalPip() {
        listOf(binding.localSurface, binding.localNoCameraPlaceholder, binding.localFocusable).forEach { view ->
            val lp = view.layoutParams as ConstraintLayout.LayoutParams
            lp.width = dp(240)
            lp.height = dp(320)
            lp.setMargins(24, 24, 24, 24)
            lp.bottomToTop = binding.callControlBar.id
            lp.endToEnd = ConstraintSet.PARENT_ID
            lp.topToTop = ConstraintSet.UNSET
            lp.startToStart = ConstraintSet.UNSET
            view.layoutParams = lp
            view.bringToFront()
        }
    }

    private fun applyRemotePip() {
        listOf(binding.remoteSurface, binding.remoteNoCameraPlaceholder, binding.remoteFocusable).forEach { view ->
            val lp = view.layoutParams as ConstraintLayout.LayoutParams
            lp.width = dp(240)
            lp.height = dp(320)
            lp.setMargins(24, 24, 24, 24)
            lp.bottomToTop = binding.callControlBar.id
            lp.endToEnd = ConstraintSet.PARENT_ID
            lp.topToTop = ConstraintSet.UNSET
            lp.startToStart = ConstraintSet.UNSET
            view.layoutParams = lp
            view.bringToFront()
        }
    }

    /** 设置 ConstraintLayout.LayoutParams — match parent（四边约束） */
    private fun setMatchParent(parent: ConstraintLayout, view: View, bottomAnchor: Int = ConstraintSet.PARENT_ID) {
        val lp = view.layoutParams as ConstraintLayout.LayoutParams
        lp.width = 0
        lp.height = 0
        lp.topToTop = ConstraintSet.PARENT_ID
        lp.bottomToBottom = bottomAnchor
        lp.startToStart = ConstraintSet.PARENT_ID
        lp.endToEnd = ConstraintSet.PARENT_ID
        lp.setMargins(0, 0, 0, 0)
        view.layoutParams = lp
    }

    /** match parent，但底边止于控制栏顶部（焦点层专用） */
    private fun setMatchParentAboveBar(parent: ConstraintLayout, view: View, barId: Int) {
        val lp = view.layoutParams as ConstraintLayout.LayoutParams
        lp.width = 0
        lp.height = 0
        lp.topToTop = ConstraintSet.PARENT_ID
        lp.bottomToTop = barId
        lp.bottomToBottom = ConstraintSet.UNSET
        lp.startToStart = ConstraintSet.PARENT_ID
        lp.endToEnd = ConstraintSet.PARENT_ID
        lp.setMargins(0, 0, 0, 0)
        view.layoutParams = lp
    }

    private fun dp(px: Int): Int =
        (px * resources.displayMetrics.density).toInt()

    private var finished = false

    private fun hangupAndFinish(sendSignal: Boolean = true) {
        if (finished) return
        finished = true
        if (sendSignal) {
            // 发送 HANGUP 信令 — 让手机端同步挂断
            SignalingClient.active?.requestHangup(
                FeatureFlags.DEVICE_ID_TV,
                FeatureFlags.DEVICE_ID_PHONE
            )
        }
        handler.removeCallbacks(durationRunnable)
        // 挂断后退出整个 TV 应用（结束同任务内所有 Activity，回到电视桌面）
        finishAffinity()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // 遥控器返回键等同挂断，避免媒体会话残留
        hangupAndFinish()
    }

    override fun onDestroy() {
        handler.removeCallbacks(durationRunnable)
        CallMediaSession.detachRenderers(null, binding.remoteSurface)
        // 整应用退出时确保媒体资源释放（stop 幂等）
        CallMediaSession.stop()
        try { binding.remoteSurface.release() } catch (_: Throwable) {}
        super.onDestroy()
    }

    private enum class FullscreenTarget { REMOTE, LOCAL }

    companion object {
        const val EXTRA_REMOTE_CAMERA_AVAILABLE = "extra_remote_camera_available"
        const val EXTRA_LOCAL_CAMERA_AVAILABLE  = "extra_local_camera_available"
        const val EXTRA_PEER_NAME               = "extra_peer_name"

        /** 便捷启动入口 — 由 MainActivity accept 后调用 */
        fun start(activity: AppCompatActivity, remoteCamera: Boolean, localCamera: Boolean, peerName: String) {
            val intent = Intent(activity, CallActivity::class.java).apply {
                putExtra(EXTRA_REMOTE_CAMERA_AVAILABLE, remoteCamera)
                putExtra(EXTRA_LOCAL_CAMERA_AVAILABLE, localCamera)
                putExtra(EXTRA_PEER_NAME, peerName)
            }
            activity.startActivity(intent)
        }
    }
}
