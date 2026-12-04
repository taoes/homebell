package com.homebell.mobile.ui

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import androidx.lifecycle.lifecycleScope
import com.homebell.core.config.FeatureFlags
import com.homebell.core.signaling.SignalingClient
import com.homebell.core.webrtc.CallMediaSession
import com.homebell.mobile.R
import com.homebell.mobile.databinding.ActivityCallScreenBinding
import kotlinx.coroutines.launch
import org.webrtc.RendererCommon

/**
 * CallScreen — 视频通话中界面。
 *
 * 关键设计（借鉴经验 1344103/833113 教训）：
 * 1. 全屏/小窗切换只改 ConstraintLayout.LayoutParams + 可见性，**不跨父容器搬 View**
 * 2. SurfaceView 始终在同一个 ConstraintLayout，SurfaceHolder 回调只绑一次
 * 3. 无摄像头占位 TextView 独立控制（cameraAvailable=false → 占位 VISIBLE / Surface GONE）
 *    — 纯音频通话仍正常进行，不阻塞信令
 * 4. 渲染器只 new 一次，全屏切换不 release / 重建 renderer
 *
 * Intent extras:
 *   EXTRA_REMOTE_CAMERA_AVAILABLE  Boolean  默认 true
 *   EXTRA_LOCAL_CAMERA_AVAILABLE   Boolean  默认 true
 *   EXTRA_PEER_NAME                String   默认 "对方"
 */
class CallScreen : AppCompatActivity() {

    private lateinit var binding: ActivityCallScreenBinding

    /** 当前全屏状态：REMOTE_FULLSCREEN（默认）或 LOCAL_FULLSCREEN */
    private var currentFullscreen = FullscreenTarget.REMOTE

    /** 通话开始时间（ms）— 用于顶部倒计时 */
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

    /** 布局里的 id 常量 — ConstraintSet 用 */
    private val ids = Ids()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 通话中跟随设备物理方向（横屏/竖屏）：即使系统开了旋转锁定也跟随，
        // 摄像头采集帧旋转随之变化，远端 TV 的画面方向自动同步。
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR
        // 保持常亮（通话中）+ 屏幕常亮
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
        )

        binding = ActivityCallScreenBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val remoteCameraOk = intent.getBooleanExtra(EXTRA_REMOTE_CAMERA_AVAILABLE, true)
        val localCameraOk = intent.getBooleanExtra(EXTRA_LOCAL_CAMERA_AVAILABLE, true)
        val peerName = intent.getStringExtra(EXTRA_PEER_NAME) ?: "对方"

        binding.callStateLabel.text = peerName

        applyCameraAvailability(localCameraOk, remoteCameraOk)

        // 对端画面是否存在以真实视频轨道为准 —— 先显示占位，收到轨道再切换到视频
        binding.remoteSurface.visibility = View.VISIBLE
        binding.remoteNoCameraPlaceholder.visibility = View.VISIBLE

        // WebRTC 渲染器初始化（本端小窗 + 远端画面）
        setupRenderers()

        // 远端视频轨道到达后隐藏占位
        lifecycleScope.launch {
            CallMediaSession.remoteVideoAvailable.collect { available ->
                if (available && remoteCameraOk) {
                    binding.remoteNoCameraPlaceholder.visibility = View.GONE
                    binding.remoteSurface.visibility = View.VISIBLE
                }
            }
        }

        // 全屏切换点击 → toggleFullscreen
        binding.remoteTapArea.setOnClickListener { toggleFullscreen(FullscreenTarget.REMOTE) }
        binding.localTapArea.setOnClickListener  { toggleFullscreen(FullscreenTarget.LOCAL)  }

        // 挂断
        binding.hangupButton.setOnClickListener { hangupAndFinish() }

        // 切换前后摄像头（仅有本端视频时可用）
        binding.switchCameraButton.visibility =
            if (CallMediaSession.hasLocalVideo) View.VISIBLE else View.GONE
        binding.switchCameraButton.setOnClickListener {
            CallMediaSession.switchCamera { isFront ->
                binding.localSurface.setMirror(isFront)
            }
        }

        // 免提（扬声器/听筒）切换
        updateSpeakerButton(CallMediaSession.speakerphoneOn.value)
        binding.speakerButton.setOnClickListener {
            CallMediaSession.setSpeakerphoneEnabled(!CallMediaSession.speakerphoneOn.value)
        }
        lifecycleScope.launch {
            CallMediaSession.speakerphoneOn.collect { updateSpeakerButton(it) }
        }

        // 对端挂断 / 本端其他入口挂断 → 关闭通话界面
        lifecycleScope.launch {
            SignalingClient.hangupSignal.collect {
                hangupAndFinish(sendSignal = false)
            }
        }

        // 默认远程全屏 + 本地小窗
        applyRemoteFullscreen()

        // 启动时长计时
        callStartMs = System.currentTimeMillis()
        handler.post(durationRunnable)
    }

    /**
     * 初始化 WebRTC 渲染器并绑定媒体会话。
     *
     * 本地小窗用 setZOrderMediaOverlay(true) 压在全屏远端 SurfaceView 之上，
     * 否则两个 SurfaceView 会互相遮挡。
     */
    private fun setupRenderers() {
        binding.localSurface.init(CallMediaSession.eglContext)
        binding.localSurface.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
        binding.localSurface.setMirror(true)

        binding.remoteSurface.init(CallMediaSession.eglContext)
        binding.remoteSurface.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        binding.remoteSurface.setMirror(false)

        CallMediaSession.attachRenderers(binding.localSurface, binding.remoteSurface)

        // 以媒体会话的真实采集状态为准（可能比 CameraX 探测更准确）
        if (CallMediaSession.hasLocalVideo) {
            binding.localSurface.visibility = View.VISIBLE
            binding.localNoCameraPlaceholder.visibility = View.GONE
        } else {
            binding.localSurface.visibility = View.GONE
            binding.localNoCameraPlaceholder.visibility = View.VISIBLE
        }
        Log.i(TAG, "WebRTC renderers ready, hasLocalVideo=${CallMediaSession.hasLocalVideo}")
    }

    /**
     * 无摄像头兼容：占位 View VISIBLE 时 SurfaceView GONE。
     * 纯音频通话不受影响 — 信令 + audio track 正常走。
     */
    /** 免提按钮状态：开启=扬声器图标高亮，关闭=听筒（静音扬声器）图标。 */
    private fun updateSpeakerButton(on: Boolean) {
        binding.speakerButton.setImageResource(
            if (on) R.drawable.ic_speaker_on else R.drawable.ic_speaker_off
        )
        binding.speakerButton.alpha = if (on) 1.0f else 0.6f
    }

    private fun applyCameraAvailability(localOk: Boolean, remoteOk: Boolean) {
        // 本地
        if (localOk) {
            binding.localSurface.visibility = View.VISIBLE
            binding.localNoCameraPlaceholder.visibility = View.GONE
        } else {
            binding.localSurface.visibility = View.GONE
            binding.localNoCameraPlaceholder.visibility = View.VISIBLE
        }
        // 远程
        if (remoteOk) {
            binding.remoteSurface.visibility = View.VISIBLE
            binding.remoteNoCameraPlaceholder.visibility = View.GONE
        } else {
            binding.remoteSurface.visibility = View.GONE
            binding.remoteNoCameraPlaceholder.visibility = View.VISIBLE
        }
    }

    /**
     * 全屏切换 — 只调 ConstraintLayout.LayoutParams + Z-order。
     * 不 removeView / addView，不改变 SurfaceHolder 绑定，渲染器实例复用。
     *
     * 借鉴经验 1344103 教训：LayoutParams 类型必须匹配父容器（ConstraintLayout.LayoutParams），
     * 不要糊成 ViewGroup.LayoutParams。
     */
    private fun toggleFullscreen(target: FullscreenTarget) {
        when (target) {
            FullscreenTarget.REMOTE -> {
                // 点远程：如果当前已全屏 → 恢复远程小窗 + 本地全屏（但默认远程应该是全屏）
                // 更合理语义：点谁谁全屏；点的那个已经全屏则恢复到"远程全屏+本地小窗"默认态
                if (currentFullscreen == FullscreenTarget.REMOTE) {
                    applyRemoteFullscreen() // 已经是 → 不动
                } else {
                    applyRemoteFullscreen()
                }
            }
            FullscreenTarget.LOCAL -> {
                if (currentFullscreen == FullscreenTarget.LOCAL) {
                    applyRemoteFullscreen() // 恢复默认
                } else {
                    applyLocalFullscreen()
                }
            }
        }
    }

    /** 远程全屏 + 本地右下小窗（默认态） */
    private fun applyRemoteFullscreen() {
        currentFullscreen = FullscreenTarget.REMOTE
        val cl = binding.root

        // 远程 + 远程占位：match parent
        setMatchParent(cl, binding.remoteSurface)
        setMatchParent(cl, binding.remoteNoCameraPlaceholder)

        // 远程全屏 tap area：match parent（盖满远程）
        setMatchParent(cl, binding.remoteTapArea)

        // 远程全屏图标：右下
        val hintLp = binding.remoteFullscreenHint.layoutParams as ConstraintLayout.LayoutParams
        hintLp.bottomToTop = binding.callControlBar.id
        hintLp.endToEnd = ConstraintSet.PARENT_ID
        hintLp.setMargins(16, 16, 16, 16)
        binding.remoteFullscreenHint.layoutParams = hintLp

        // 本地 SurfaceView + 占位 + tap：右下小窗
        applyLocalPip()
    }

    /** 本地全屏 + 远程右下小窗 */
    private fun applyLocalFullscreen() {
        currentFullscreen = FullscreenTarget.LOCAL
        val cl = binding.root

        // 本地 SurfaceView + 占位 + tap area → match parent
        setMatchParent(cl, binding.localSurface)
        setMatchParent(cl, binding.localNoCameraPlaceholder)
        setMatchParent(cl, binding.localTapArea)

        // 远程 → pip 右下
        applyRemotePip()
    }

    /** 本地 PiP 右下小窗（120x160） */
    private fun applyLocalPip() {
        val pipIds = listOf(
            binding.localSurface,
            binding.localNoCameraPlaceholder,
            binding.localTapArea
        )
        pipIds.forEach { view ->
            val lp = view.layoutParams as ConstraintLayout.LayoutParams
            lp.width = dp(120)
            lp.height = dp(160)
            lp.setMargins(16, 16, 16, 16)
            lp.bottomToTop = binding.callControlBar.id
            lp.endToEnd = ConstraintSet.PARENT_ID
            lp.topToTop = ConstraintSet.UNSET
            lp.startToStart = ConstraintSet.UNSET
            view.layoutParams = lp
            view.bringToFront() // 叠在远程上
        }
    }

    /** 远程 PiP 右下小窗 */
    private fun applyRemotePip() {
        val pipIds = listOf(
            binding.remoteSurface,
            binding.remoteNoCameraPlaceholder,
            binding.remoteTapArea
        )
        pipIds.forEach { view ->
            val lp = view.layoutParams as ConstraintLayout.LayoutParams
            lp.width = dp(120)
            lp.height = dp(160)
            lp.setMargins(16, 16, 16, 16)
            lp.bottomToTop = binding.callControlBar.id
            lp.endToEnd = ConstraintSet.PARENT_ID
            lp.topToTop = ConstraintSet.UNSET
            lp.startToStart = ConstraintSet.UNSET
            view.layoutParams = lp
            view.bringToFront()
        }
        // 远程全屏图标隐藏
        binding.remoteFullscreenHint.visibility = View.GONE
    }

    /** 设 ConstraintLayout.LayoutParams → match parent（四边约束） */
    private fun setMatchParent(parent: ConstraintLayout, view: View) {
        val lp = view.layoutParams as ConstraintLayout.LayoutParams
        lp.width = 0
        lp.height = 0
        lp.topToTop = ConstraintSet.PARENT_ID
        lp.bottomToBottom = ConstraintSet.PARENT_ID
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
            // 发送 HANGUP 信令 — 让对端同步挂断（CallScreen 之前是 TODO，没发信令）
            SignalingClient.active?.requestHangup(
                FeatureFlags.DEVICE_ID_PHONE,
                FeatureFlags.DEVICE_ID_TV
            )
        }
        handler.removeCallbacks(durationRunnable)
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // 返回键等同挂断，避免媒体会话残留
        hangupAndFinish()
    }

    override fun onDestroy() {
        handler.removeCallbacks(durationRunnable)
        CallMediaSession.detachRenderers(binding.localSurface, binding.remoteSurface)
        try { binding.localSurface.release() } catch (_: Throwable) {}
        try { binding.remoteSurface.release() } catch (_: Throwable) {}
        super.onDestroy()
    }

    private enum class FullscreenTarget { REMOTE, LOCAL }

    /** 防止 const 的 R.id 重复使用 — 内部小类 */
    private class Ids

    companion object {
        private const val TAG = "CallScreen"
        const val EXTRA_REMOTE_CAMERA_AVAILABLE = "extra_remote_camera_available"
        const val EXTRA_LOCAL_CAMERA_AVAILABLE  = "extra_local_camera_available"
        const val EXTRA_PEER_NAME               = "extra_peer_name"

        /** 便捷启动入口 — 由 MainActivity CALLING→CONNECTED 时调用 */
        fun start(
            activity: AppCompatActivity,
            localCamera: Boolean,
            remoteCamera: Boolean,
            peerName: String
        ) {
            val intent = Intent(activity, CallScreen::class.java).apply {
                putExtra(EXTRA_LOCAL_CAMERA_AVAILABLE, localCamera)
                putExtra(EXTRA_REMOTE_CAMERA_AVAILABLE, remoteCamera)
                putExtra(EXTRA_PEER_NAME, peerName)
            }
            activity.startActivity(intent)
        }
    }
}
