package com.homebell.tv

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
 * 2. 无摄像头占位区域独立控制 visibility — 纯音频通话正常
 * 3. 遥控器 OK → focusable 层触发 toggleFullscreen
 *
 * 本地小窗：直接把 CallMediaSession 的本地视频轨道渲染到 TextureViewRenderer。
 * 不使用 SurfaceView + UVC addSurface —— 该 SurfaceView 层在本机被置于窗口层之下
 * （SurfaceFlinger rel Z = -1），会被远端全屏/窗口背景完全遮挡，表现为小窗全黑。
 */
class CallActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCallBinding

    private var currentFullscreen = FullscreenTarget.REMOTE
    private var localCameraOk = true
    /** 本地小窗是否已被用户关闭（仅隐藏自画面，不影响上行视频） */
    private var selfViewHidden = false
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
        localCameraOk = intent.getBooleanExtra(EXTRA_LOCAL_CAMERA_AVAILABLE, true)
        val peerName = intent.getStringExtra(EXTRA_PEER_NAME) ?: "手机"

        binding.callStateLabel.text = peerName

        applyCameraAvailability(localCameraOk, remoteCameraOk)

        // 对端画面是否存在以真实视频轨道为准 —— 先显示占位，收到轨道再切换到视频
        binding.remoteSurface.visibility = View.VISIBLE
        binding.remoteNoCameraPlaceholder.visibility = View.VISIBLE

        // WebRTC 渲染器：远端全屏 + 本地 UVC 小窗（都走 TextureView，避免 SurfaceView 图层问题）
        binding.remoteSurface.init(CallMediaSession.eglContext)
        binding.remoteSurface.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        binding.remoteSurface.setMirror(false)
        binding.localSurface.init(CallMediaSession.eglContext)
        // 保持视频原始比例，完整显示不裁剪（窗口本身也是 16:9）
        binding.localSurface.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        binding.localSurface.setMirror(false)
        CallMediaSession.attachRenderers(binding.localSurface, binding.remoteSurface)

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

        // 本地小窗「×」→ 关闭本地画面；关闭后点击占位可重新打开
        binding.localCloseButton.setOnClickListener { hideLocalSelfView() }
        binding.localNoCameraPlaceholder.setOnClickListener {
            if (selfViewHidden) showLocalSelfView()
        }

        // 挂断
        binding.hangupButton.setOnClickListener { hangupAndFinish() }

        // 对端挂断 / 本端挂断 → 关闭通话界面
        lifecycleScope.launch {
            SignalingClient.hangupSignal.collect {
                hangupAndFinish(sendSignal = false)
            }
        }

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
            binding.localCloseButton.visibility = View.VISIBLE
        } else {
            binding.localSurface.visibility = View.GONE
            binding.localNoCameraPlaceholder.visibility = View.VISIBLE
            binding.localCloseButton.visibility = View.GONE
            binding.localPlaceholderText.text = getString(R.string.tv_local_no_camera)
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

    /** 关闭本地自画面（仅隐藏小窗，仍继续向对端发送视频）。 */
    private fun hideLocalSelfView() {
        selfViewHidden = true
        binding.localSurface.visibility = View.GONE
        binding.localFocusable.visibility = View.GONE
        binding.localCloseButton.visibility = View.GONE
        binding.localPlaceholderText.text = getString(R.string.tv_local_preview_closed)
        binding.localNoCameraPlaceholder.isFocusable = true
        binding.localNoCameraPlaceholder.isClickable = true
        binding.localNoCameraPlaceholder.visibility = View.VISIBLE
        binding.localNoCameraPlaceholder.requestFocus()
    }

    /** 重新打开本地自画面。 */
    private fun showLocalSelfView() {
        if (!localCameraOk) return
        selfViewHidden = false
        binding.localSurface.visibility = View.VISIBLE
        binding.localFocusable.visibility = View.VISIBLE
        binding.localCloseButton.visibility =
            if (currentFullscreen == FullscreenTarget.REMOTE) View.VISIBLE else View.GONE
        binding.localNoCameraPlaceholder.isFocusable = false
        binding.localNoCameraPlaceholder.isClickable = false
        binding.localPlaceholderText.text = getString(R.string.tv_local_no_camera)
        binding.localNoCameraPlaceholder.visibility = View.GONE
        binding.localFocusable.requestFocus()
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

    /** 远程全屏 + 本地右上 PiP */
    private fun applyRemoteFullscreen() {
        currentFullscreen = FullscreenTarget.REMOTE
        val cl = binding.root

        // 远程 → match parent（顶部状态栏、底部控制栏 overlay）
        setMatchParent(cl, binding.remoteSurface, bottomAnchor = binding.callControlBar.id)
        setMatchParent(cl, binding.remoteNoCameraPlaceholder, bottomAnchor = binding.callControlBar.id)
        // 焦点层必须止于控制栏上方：否则它铺到屏幕底部，会把挂断按钮包在自身范围内，
        // D-Pad 向下「找不到下方可聚焦控件」，焦点永远切不到挂断按钮。
        setMatchParentAboveBar(cl, binding.remoteFocusable, binding.callControlBar.id)

        // 本地 → PiP 右上
        applyPip(binding.localSurface, binding.localNoCameraPlaceholder, binding.localFocusable)
        binding.localCloseButton.visibility =
            if (localCameraOk && !selfViewHidden) View.VISIBLE else View.GONE
        binding.localCloseButton.bringToFront()
    }

    /** 本地全屏 + 远程右上 PiP */
    private fun applyLocalFullscreen() {
        currentFullscreen = FullscreenTarget.LOCAL
        val cl = binding.root

        setMatchParent(cl, binding.localSurface, bottomAnchor = binding.callControlBar.id)
        setMatchParent(cl, binding.localNoCameraPlaceholder, bottomAnchor = binding.callControlBar.id)
        setMatchParentAboveBar(cl, binding.localFocusable, binding.callControlBar.id)

        // 本地全屏时不显示小窗关闭按钮（避免与全屏画面混淆）
        binding.localCloseButton.visibility = View.GONE

        applyPip(binding.remoteSurface, binding.remoteNoCameraPlaceholder, binding.remoteFocusable)
    }

    /**
     * 画中画小窗：右上角、16:9（与视频比例一致），配合 SCALE_ASPECT_FIT 不裁剪。
     */
    private fun applyPip(vararg views: View) {
        views.forEach { view ->
            val lp = view.layoutParams as ConstraintLayout.LayoutParams
            lp.width = dp(PIP_WIDTH_DP)
            lp.height = 0
            lp.dimensionRatio = PIP_ASPECT_RATIO
            lp.setMargins(0, dp(PIP_MARGIN_DP), dp(PIP_MARGIN_DP), 0)
            lp.topToTop = ConstraintSet.PARENT_ID
            lp.bottomToBottom = ConstraintSet.UNSET
            lp.bottomToTop = ConstraintSet.UNSET
            lp.endToEnd = ConstraintSet.PARENT_ID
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
        lp.dimensionRatio = null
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
        lp.dimensionRatio = null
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
        CallMediaSession.detachRenderers(binding.localSurface, binding.remoteSurface)
        // 整应用退出时确保媒体资源释放（stop 幂等）
        CallMediaSession.stop()
        try { binding.remoteSurface.release() } catch (_: Throwable) {}
        try { binding.localSurface.release() } catch (_: Throwable) {}
        super.onDestroy()
    }

    private enum class FullscreenTarget { REMOTE, LOCAL }

    companion object {
        const val EXTRA_REMOTE_CAMERA_AVAILABLE = "extra_remote_camera_available"
        const val EXTRA_LOCAL_CAMERA_AVAILABLE  = "extra_local_camera_available"
        const val EXTRA_PEER_NAME               = "extra_peer_name"

        /** 画中画小窗宽度与边距，宽高比固定 16:9（与摄像头输出一致，配合 FIT 不裁剪） */
        private const val PIP_WIDTH_DP = 200
        private const val PIP_MARGIN_DP = 24
        private const val PIP_ASPECT_RATIO = "16:9"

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
