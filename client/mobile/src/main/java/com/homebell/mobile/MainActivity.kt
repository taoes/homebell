package com.homebell.mobile

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import com.homebell.core.config.AppSettings
import com.homebell.core.config.FeatureFlags
import com.homebell.core.signaling.ConnectionState
import com.homebell.core.signaling.SignalingClient
import com.homebell.core.tv.TvRemoteClient
import com.homebell.core.state.CallState
import com.homebell.mobile.call.PhoneCallManager
import com.homebell.mobile.databinding.ActivityMainBinding
import com.homebell.mobile.service.SignalingService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * HomeBell Mobile — MainActivity（拨号界面）
 *
 * 界面布局:
 *   ┌────────────────────────────────────────────┐
 *   │  HomeBell                     [⚙ 设置]      │
 *   ├────────────────────────────────────────────┤
 *   │ ┌─ Card ─────────────────────────────────┐ │
 *   │ │ ● Signaling: ONLINE                    │ │
 *   │ │ 状态：空闲                             │ │
 *   │ └────────────────────────────────────────┘ │
 *   │                          ┌────────────┐    │
 *   │                          │ PreviewView│    │
 *   │                          │ 摄像头缩略 │    │
 *   │                          └────────────┘    │
 *   │                                            │
 *   │            [ 📞 呼叫 TV ]                  │
 *   └────────────────────────────────────────────┘
 *
 * 无摄像头兼容：
 *   - CameraManager.getCameraIdList() 空 → 预览占位显示"未检测到摄像头"
 *   - AppSettings.isCameraAllowed=false → 不申请 CAMERA 权限 → 占位
 *   - 两种情况 Call TV 按钮行为不变（发起信令，只是没有视频上行）
 *
 * 连接状态反馈（独立来源，按经验说不要用上层替代下层）：
 *   - SignalingClient.connectionState (WebSocket level) → ● ONLINE/OFFLINE
 *   - stateMachine.state (call level) → 状态：空闲/呼叫中/通话中
 */
class MainActivity : AppCompatActivity() {

    private val tag = "MainActivity"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var binding: ActivityMainBinding
    private lateinit var signalingClient: SignalingClient
    private lateinit var cameraExecutor: ExecutorService
    private var cameraProvider: ProcessCameraProvider? = null
    private var localCameraAvailable: Boolean = false
    private var signalingUrl: String? = null
    private var healthJob: kotlinx.coroutines.Job? = null
    /** 呼叫前“确认/唤起 TV 界面”的流程进行中，避免重复点击 */
    private var wakeInProgress: Boolean = false

    companion object {
        private val REQUIRED_PERMS = buildList {
            add(Manifest.permission.INTERNET)
            add(Manifest.permission.ACCESS_NETWORK_STATE)
            add(Manifest.permission.RECORD_AUDIO)
            // 来电全屏通知需要（Android 13+），否则后台来电只能静默进通知栏
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
        private val CAMERA_PERM = Manifest.permission.CAMERA
    }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { perms ->
        val cameraGranted = perms[CAMERA_PERM] ?: false
        val allowed = perms.all { (_, granted) -> granted }
        Log.i(tag, "Permissions result: allowed=$allowed camera=$cameraGranted")
        if (allowed) startSignaling()
        else Toast.makeText(this, "缺少必要权限", Toast.LENGTH_SHORT).show()

        if (cameraGranted && AppSettings.isCameraAllowed(this)) {
            startCameraPreview()
        } else {
            showNoCameraPlaceholder()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // ★ 初始化 AppSettings — 读 SharedPreferences，写入 StateFlow
        AppSettings.init(this)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // 设置按钮
        binding.settingsButton.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        // 退出按钮（回到桌面，App 不杀进程 — 保留信令连接）
        binding.exitButton.setOnClickListener {
            moveTaskToBack(true)
            finish()
        }

        cameraExecutor = Executors.newSingleThreadExecutor()

        // HANGUP 按钮初始化
        setupHangupButton()

        // 权限 + 摄像头探测
        requestNecessaryPermissionsAndCamera()

        // 呼叫逻辑统一由 PhoneCallManager 承担（进程内单例，与保活服务共享）
        PhoneCallManager.attach(this)
        // 后台保活：常驻前台服务，保证 TV 能从后台呼叫到手机
        if (AppSettings.isKeepAliveEnabled(this)) {
            SignalingService.start(this)
        }
    }

    /**
     * 权限请求策略：
     *   1. 必需权限（INTERNET / ACCESS_NETWORK_STATE / RECORD_AUDIO）—— 必须有
     *   2. 摄像头权限 —— 用户允许 & 设备有摄像头 → 才申请
     *   3. 无摄像头 / 用户禁用 → 只申请必需权限
     */
    private fun requestNecessaryPermissionsAndCamera() {
        val needCamera = AppSettings.isCameraAllowed(this) && hasCameraHardware()

        // 先申请必需权限 + 条件性摄像头
        val all = REQUIRED_PERMS.toMutableList()
        if (needCamera) all.add(CAMERA_PERM)

        val missing = all.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (missing.isEmpty()) {
            startSignaling()
            if (needCamera) startCameraPreview() else showNoCameraPlaceholder()
        } else {
            permLauncher.launch(missing.toTypedArray())
        }
    }

    private fun hasCameraHardware(): Boolean {
        val manager = getSystemService(CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        return manager.cameraIdList.isNotEmpty()
    }

    private fun showNoCameraPlaceholder() {
        binding.previewView.visibility = View.GONE
        binding.noCameraPlaceholder.visibility = View.VISIBLE
    }

    private fun startCameraPreview() {
        binding.noCameraPlaceholder.visibility = View.GONE
        binding.previewView.visibility = View.VISIBLE

        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            try {
                val provider = cameraProviderFuture.get()
                provider.unbindAll()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(binding.previewView.surfaceProvider)
                }
                provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA.let { sel ->
                        // 如果没有后置，尝试前置
                        try { provider.bindToLifecycle(this, sel, preview); return@addListener }
                        catch (_: Exception) {}
                        CameraSelector.DEFAULT_FRONT_CAMERA
                    },
                    preview
                )
                cameraProvider = provider
                localCameraAvailable = true
                Log.i(tag, "CameraX preview started")
            } catch (e: Exception) {
                Log.w(tag, "CameraX 启动失败 — 本地无摄像头也能进行纯音频通话: ${e.message}")
                localCameraAvailable = false
                showNoCameraPlaceholder()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun startSignaling() {
        // 用 AppSettings 里的 URL（可能是用户自定义的）
        // ⚠️ 必须与 PhoneCallManager / SignalingService 共用进程内单例，
        // 否则多条 WebSocket 会互相干扰连接状态。
        val url = AppSettings.getSignalingUrl(this)
        signalingUrl = url
        signalingClient = SignalingClient.getOrCreate(
            deviceId = FeatureFlags.DEVICE_ID_PHONE,
            url = url
        )

        scope.launch {
            signalingClient.connect()
        }

        // 观察连接状态（独立状态源 — SignalingClient.connectionState）
        scope.launch {
            signalingClient.connectionState.collect { state ->
                runOnUiThread {
                    updateConnectionStatusUI(state)
                }
            }
        }

        // 观察通话状态（状态机归 PhoneCallManager — 媒体启动与界面跳转也在它内部完成）
        scope.launch {
            PhoneCallManager.state.collect { state ->
                runOnUiThread { updateCallStateUI(state) }
            }
        }

        // 每 5 秒健康检查：连接断开则自动重连
        healthJob?.cancel()
        healthJob = scope.launch {
            while (isActive) {
                delay(5_000)
                val state = signalingClient.connectionState.value
                if (state == ConnectionState.DISCONNECTED || state == ConnectionState.FAILED) {
                    Log.i(tag, "健康检查：连接未建立，尝试重连")
                    signalingClient.connect()
                }
            }
        }

        // 手动刷新电视状态
        binding.refreshTvButton.setOnClickListener { refreshTvStatus() }

        // Call TV 按钮 —— 先确认 TV 界面在前台，不在则通过后端 ADB 唤起，再发起呼叫
        binding.callButton.setOnClickListener {
            if (PhoneCallManager.state.value != CallState.IDLE || wakeInProgress) return@setOnClickListener
            wakeInProgress = true
            binding.callButton.isEnabled = false
            val ctx = this

            scope.launch {
                var st = withContext(Dispatchers.IO) { TvRemoteClient.state(ctx) }
                if (st?.online == true && st.foreground && st.screenOn) {
                    Log.i(tag, "TV 已在前台且亮屏，直接呼叫")
                } else {
                    Log.i(tag, "TV 未就绪 (online=${st?.online}, foreground=${st?.foreground}, screenOn=${st?.screenOn}) → 唤起 Activity")
                    val opened = withContext(Dispatchers.IO) { TvRemoteClient.open(ctx) }
                    Log.i(tag, "唤起 TV 结果 ok=${opened?.ok} screenOn=${opened?.screenOn} error=${opened?.error}")

                    // 电视息屏 → 后端拒绝打开，本次不发起呼叫
                    if (opened != null && !opened.ok && opened.error == "screen_off") {
                        Toast.makeText(ctx, "电视已息屏，未发起呼叫", Toast.LENGTH_SHORT).show()
                        wakeInProgress = false
                        binding.callButton.isEnabled = true
                        return@launch
                    }

                    // 等待 TV 亮屏、上线且界面到前台（最多约 6 秒）
                    var attempts = 0
                    while (attempts < 12 && !(st?.online == true && st?.foreground == true && st?.screenOn == true)) {
                        delay(500)
                        st = withContext(Dispatchers.IO) { TvRemoteClient.state(ctx) }
                        attempts++
                    }
                    Log.i(tag, "TV 最终状态 online=${st?.online} foreground=${st?.foreground} screenOn=${st?.screenOn}")
                    if (st?.online != true) {
                        Toast.makeText(ctx, "电视未就绪，尝试直接呼叫", Toast.LENGTH_SHORT).show()
                    }
                }

                wakeInProgress = false
                binding.callButton.isEnabled = true
                PhoneCallManager.startOutgoingCall()
            }
        }
    }

    private fun updateConnectionStatusUI(state: ConnectionState) {
        val (text, dotColor) = when (state) {
            ConnectionState.CONNECTED -> getString(R.string.status_online) to R.color.homebell_online
            ConnectionState.CONNECTING, ConnectionState.NETWORK_LOSS, ConnectionState.RECONNECTING ->
                getString(R.string.status_connecting) to R.color.homebell_primary
            ConnectionState.DISCONNECTED -> getString(R.string.status_offline) to R.color.homebell_offline
            else -> getString(R.string.status_connecting) to R.color.homebell_text_secondary
        }
        binding.signalingStatusText.text = "服务状态 · $text"
        binding.signalingDot.backgroundTintList =
            android.content.res.ColorStateList.valueOf(getColor(dotColor))
    }

    private fun updateCallStateUI(state: CallState) {
        // 主叫/被叫都可能在 RINGING/CALLING/CONNECTED — 媒体与界面由 PhoneCallManager 调度
        val (callText, callBtnVisible, hangupBtnVisible, showRinging, ringingLabel) = when (state) {
            CallState.IDLE -> Quint(getString(R.string.status_call_idle), true, false, false, "")
            // 呼叫中（未接通）也显示挂断按钮，允许主动取消
            CallState.CALLING -> Quint(getString(R.string.status_call_calling), false, true, true, "正在呼叫 TV…")
            CallState.RINGING -> Quint("来电…", false, false, true, "TV 正在呼叫你…")
            CallState.CONNECTED -> Quint(getString(R.string.status_call_connected), false, true, false, "")
            else -> Quint("…", false, false, false, "")
        }
        binding.callStateText.text = callText
        binding.callButton.visibility = if (callBtnVisible) android.view.View.VISIBLE else android.view.View.GONE
        binding.hangupButton.visibility = if (hangupBtnVisible) android.view.View.VISIBLE else android.view.View.GONE
        binding.ringingText.visibility = if (showRinging) android.view.View.VISIBLE else android.view.View.GONE
        if (showRinging) binding.ringingText.text = ringingLabel

        if (state == CallState.CONNECTED || state == CallState.IDLE) {
            // 通话页会解绑 CameraX，回到首页/通话开始时释放本端相机占用
            if (state == CallState.CONNECTED) {
                cameraProvider?.unbindAll()
                cameraProvider = null
            }
        }
    }

    /** HANGUP 按钮（独立按钮 — CONNECTED/CALLING 态点击挂断或取消） */
    private fun setupHangupButton() {
        binding.hangupButton.setOnClickListener {
            PhoneCallManager.hangup()
        }
    }

    /** 5-tuple helper — 避免写 data class。 */
    private data class Quint<A, B, C, D, E>(
        val a: A, val b: B, val c: C, val d: D, val e: E
    )

    override fun onResume() {
        super.onResume()
        // 设置页改了信令地址 → 回到首页立即重连（getOrCreate 会关闭旧连接并重建，
        // PhoneCallManager 内部同步重绑）
        if (::signalingClient.isInitialized && AppSettings.getSignalingUrl(this) != signalingUrl) {
            startSignaling()
        }
        PhoneCallManager.attach(this)
        // 通话页会解绑 CameraX，回到首页重新恢复预览
        if (AppSettings.isCameraAllowed(this) &&
            hasCameraHardware() &&
            ContextCompat.checkSelfPermission(this, CAMERA_PERM) == PackageManager.PERMISSION_GRANTED
        ) {
            startCameraPreview()
        }
        // 每次回到首页刷新一次电视状态
        refreshTvStatus()
    }

    /** 查询并展示电视端状态（在线/亮屏/锁屏/前台/关机）。 */
    private fun refreshTvStatus() {
        binding.tvStatusText.text = "电视状态 · 获取中…"
        scope.launch {
            val st = withContext(Dispatchers.IO) { TvRemoteClient.state(this@MainActivity) }
            if (st == null) {
                binding.tvStatusText.text = "电视状态 · 后端不可达"
                binding.tvDetailText.text = ""
                return@launch
            }
            val conn = if (st.online) "在线" else "离线"
            val power = when {
                st.poweredOff -> "已关机/离线"
                !st.reachable -> "ADB 不可达"
                st.screenState == "on" -> "亮屏"
                st.screenState == "off" -> "息屏"
                st.screenState == "dozing" -> "休眠"
                else -> "屏幕未知"
            }
            val lock = when {
                !st.reachable -> "锁屏未知"
                st.locked -> "已锁屏"
                else -> "未锁屏"
            }
            binding.tvStatusText.text = "电视 · $conn · $power · $lock"
            binding.tvDetailText.text = when {
                !st.reachable -> "前台：未知"
                st.foreground -> "前台：HomeBell"
                st.resumed.isNotBlank() -> "前台：${st.resumed}"
                else -> "前台：桌面/其他"
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // 不关闭共享信令连接、不释放媒体会话 — 它们由 PhoneCallManager / 保活服务持有，
        // 保证 Activity 销毁后仍能收到 TV 来电、通话不被打断。
        cameraExecutor.shutdown()
        cameraProvider?.unbindAll()
    }
}
