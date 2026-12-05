package com.homebell.tv

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.util.Log
import android.view.SurfaceHolder
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.homebell.core.config.AppSettings
import com.homebell.core.config.FeatureFlags
import com.homebell.core.signaling.ConnectionState
import com.homebell.core.signaling.MessageType
import com.homebell.core.signaling.SignalingClient
import com.homebell.core.signaling.SignalingMessage
import com.homebell.core.state.CallEvent
import com.homebell.core.state.CallState
import com.homebell.core.state.CallStateMachine
import com.homebell.core.tv.PhoneRemoteClient
import com.homebell.core.webrtc.CallMediaSession
import com.homebell.tv.camera.UvcCameraSource
import com.homebell.tv.databinding.ActivityMainBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * HomeBell TV — MainActivity
 *
 * 主界面（深色 Leanback 风格 + D-Pad focusable）:
 *   ┌──────────────────────────────────────────────┐
 *   │  HomeBell                       [⚙ 设置]     │
 *   ├───────────────────┬──────────────────────────┤
 *   │  ● Signaling: 在线│                          │
 *   │  来电中…           │   SurfaceView (UVC预览)  │
 *   │  UVC: 已检测到     │                          │
 *   │                    │                          │
 *   ├───────────────────┴──────────────────────────┤
 *   │    ✅ 接听      ❌ 拒绝      (来电时弹出)      │
 *   └──────────────────────────────────────────────┘
 *
 * 遥控器操作：
 *   - D-Pad 上下左右: 在 focusable 控件间导航
 *   - OK/Enter: 触发按钮点击 / 确认 EditText
 *   - Back: 返回 / 关闭弹窗
 *
 * 无摄像头兼容：
 *   - UsbManager.deviceList 无 class=14 (USB Video) → 占位 TextView
 *   - SurfaceView visibility=gone，显示"未检测到 USB 摄像头"
 */
class MainActivity : AppCompatActivity() {

    private val tag = "TV.MainActivity"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var binding: ActivityMainBinding
    private lateinit var signalingClient: SignalingClient
    private lateinit var stateMachine: CallStateMachine
    private var localCameraAvailable: Boolean = false
    private var uvcPreviewBound = false
    private var signalingUrl: String? = null
    private var healthJob: kotlinx.coroutines.Job? = null
    /** true = 本次通话由 TV 发起（主叫，本端发 SDP_OFFER） */
    private var tvIsCaller = false
    /** 主叫接通后只跳一次通话界面 */
    private var callerJumped = false
    private var callTimeoutJob: kotlinx.coroutines.Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        AppSettings.init(this)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        stateMachine = CallStateMachine()

        // 麦克风 / 摄像头运行时权限（TV 端上行音频所需）
        ensureMediaPermissions()

        // 顶栏设置按钮（遥控器 OK 触发）
        binding.settingsButton.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        // 呼叫手机（TV 主叫）+ 呼叫中取消
        binding.callPhoneButton.setOnClickListener { onCallPhone() }
        binding.hangupButton.setOnClickListener {
            // CALLING 态 = 取消呼叫；其它状态兜底挂断
            signalingClient.requestHangup(FeatureFlags.DEVICE_ID_TV, FeatureFlags.DEVICE_ID_PHONE)
        }

        // 悬浮窗权限（后台来电拉起界面的关键）
        ensureOverlayPermission()

        // UVC USB 摄像头探测
        probeUvcCamera()

        // 默认焦点放在预览卡片上，避免设置齿轮一开机就高亮
        binding.cameraPreviewContainer.requestFocus()

        // 开始信令
        startSignaling()

        // 手机在线状态
        refreshPhoneStatus()
    }

    private val mediaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        Log.i(tag, "媒体权限结果: $result")
    }

    private fun ensureMediaPermissions() {
        val perms = arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            mediaPermissionLauncher.launch(missing.toTypedArray())
        }
    }

    /**
     * 探测 UVC USB 摄像头（Xiaomi TV S65 通过 USB UVC 接入）。
     * USB Video class = 14 (0x0E)。
     */
    private fun probeUvcCamera() {
        val usb = getSystemService(Context.USB_SERVICE) as UsbManager
        val devices = usb.deviceList.values.toList()

        val uvc = devices.filter { UvcCameraSource.isVideoDevice(it) }
        if (uvc.isNotEmpty()) {
            Log.i(tag, "UVC 摄像头已检测到: ${uvc.map { it.deviceName }}")
            localCameraAvailable = true
            binding.cameraStatusText.text = getString(R.string.tv_camera_detected)
            binding.noCameraPlaceholder.visibility = android.view.View.GONE
            binding.uvcSurfaceView.visibility = android.view.View.VISIBLE

            // UVC 预览：插上摄像头后由 UvcCameraSource 接管（首次会弹 USB 授权）
            // 只在首次探测时注册回调，避免每次 onResume 重复添加
            if (!uvcPreviewBound) {
                uvcPreviewBound = true
                val uvcSource = UvcCameraSource.get(this)
                binding.uvcSurfaceView.holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {
                        Log.i(tag, "UVC SurfaceView created — 启动预览")
                        uvcSource.startPreview(holder.surface)
                    }
                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                        uvcSource.stopPreview(holder.surface)
                    }
                })
                if (binding.uvcSurfaceView.holder.surface.isValid) {
                    uvcSource.startPreview(binding.uvcSurfaceView.holder.surface)
                }
            }
        } else {
            Log.w(tag, "UVC 摄像头未检测到 — 显示占位")
            binding.cameraStatusText.text = getString(R.string.tv_camera_not_detected)
            binding.uvcSurfaceView.visibility = android.view.View.GONE
            binding.noCameraPlaceholder.visibility = android.view.View.VISIBLE
        }
    }

    private fun startSignaling() {
        val url = AppSettings.getSignalingUrl(this)
        signalingUrl = url
        // 与 SignalingService 共用同一条 WebSocket（避免重复注册、状态互相干扰）
        signalingClient = SignalingClient.getOrCreate(
            deviceId = FeatureFlags.DEVICE_ID_TV,
            url = url
        )

        scope.launch {
            signalingClient.connect()
        }

        // 连接状态（独立状态源 — SignalingClient.connectionState）
        scope.launch {
            signalingClient.connectionState.collect { state ->
                runOnUiThread { updateSignalingStatusUI(state) }
            }
        }

        // 来话 / SDP 消息
        scope.launch {
            signalingClient.incomingMessages.collect { msg ->
                Log.d(tag, "Incoming TV: ${msg.toShortLog()}")
                runOnUiThread {
                    when (msg.type) {
                        MessageType.RING -> {
                            tvIsCaller = false
                            stateMachine.onEvent(CallEvent.IncomingRing)
                            bringToFrontForIncomingCall()
                            // 电视端免接听确认：收到来电直接接通
                            onAccept()
                        }
                        MessageType.ACCEPT -> stateMachine.onEvent(CallEvent.IncomingAccept)
                        MessageType.REJECT -> {
                            if (tvIsCaller) {
                                Toast.makeText(this@MainActivity, "手机拒绝了通话", Toast.LENGTH_SHORT).show()
                            }
                            stateMachine.onEvent(CallEvent.IncomingReject)
                        }
                        MessageType.HANGUP -> stateMachine.onEvent(CallEvent.IncomingHangup)
                        MessageType.MEDIA_TRANSPORT_CONFIG -> {
                            Log.i(tag, "SFU transport 参数下发: role=${msg.payload["role"]}")
                            // TODO: 初始化 mediasoup ConsumerTransport（方案 1 SFU 媒体协商）
                        }
                        else -> { /* SDP/ICE 等 P2P 后续处理 */ }
                    }
                }
            }
        }

        // 通话状态
        scope.launch {
            stateMachine.state.collect { state ->
                runOnUiThread { updateCallStateUI(state) }
            }
        }

        // 挂断事件（本端主动 / 对端 HANGUP）→ 释放媒体 + 状态机回 IDLE + 收起来话卡片
        scope.launch {
            SignalingClient.hangupSignal.collect {
                CallMediaSession.stop()
                stateMachine.onEvent(CallEvent.IncomingHangup)
                if (stateMachine.state.value == CallState.HANGING_UP) {
                    stateMachine.onEvent(CallEvent.Hangup)
                }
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
    }

    /**
     * TV 主叫：向手机发起通话。
     * 后端 /api/phone/state 可查在线状态（不可达时仍尝试呼叫，由超时兜底）。
     */
    private fun onCallPhone() {
        if (stateMachine.state.value != CallState.IDLE) return
        binding.callPhoneButton.isEnabled = false
        scope.launch {
            val isOnline = withContext(kotlinx.coroutines.Dispatchers.IO) {
                PhoneRemoteClient.online(this@MainActivity)
            }
            binding.callPhoneButton.isEnabled = true
            if (isOnline == false) {
                Toast.makeText(
                    this@MainActivity,
                    "手机不在线 — 请确认手机端 HomeBell 正在后台运行",
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }
            tvIsCaller = true
            callerJumped = false
            stateMachine.onEvent(CallEvent.Call)
            signalingClient.send(SignalingMessage(
                type = MessageType.CALL,
                from = FeatureFlags.DEVICE_ID_TV,
                to = FeatureFlags.DEVICE_ID_PHONE
            ))
            Log.i(tag, "CALL → phone 已发送")
            startCallTimeout()
        }
    }

    /** 主叫 30 秒未接通 → 自动取消。 */
    private fun startCallTimeout() {
        callTimeoutJob?.cancel()
        callTimeoutJob = scope.launch {
            delay(30_000)
            if (stateMachine.state.value == CallState.CALLING) {
                Log.i(tag, "呼叫手机超时未接听")
                Toast.makeText(this@MainActivity, "手机未接听", Toast.LENGTH_SHORT).show()
                signalingClient.requestHangup(
                    FeatureFlags.DEVICE_ID_TV,
                    FeatureFlags.DEVICE_ID_PHONE
                )
            }
        }
    }

    /** 主叫收到 ACCEPT → 启动媒体（本端发 Offer）并进入通话界面。 */
    private fun startCallerMedia() {
        callerJumped = true
        callTimeoutJob?.cancel()
        callTimeoutJob = null

        val uvc = UvcCameraSource.get(this)
        if (uvc.hasDevice()) {
            CallMediaSession.setExternalVideoCapturer(uvc.createVideoCapturer())
            uvc.open()
            Log.i(tag, "主叫通话使用 USB UVC 摄像头作为本端视频源")
        }

        CallMediaSession.start(
            context = applicationContext,
            signaling = signalingClient,
            from = FeatureFlags.DEVICE_ID_TV,
            to = FeatureFlags.DEVICE_ID_PHONE,
            caller = true
        )

        CallActivity.start(
            activity = this,
            remoteCamera = true,
            localCamera = localCameraAvailable,
            peerName = "手机"
        )
    }

    /** 查询并展示手机端在线状态。 */
    private fun refreshPhoneStatus() {
        binding.phoneStatusText.text = "手机 · 获取中…"
        scope.launch {
            val on = withContext(kotlinx.coroutines.Dispatchers.IO) {
                PhoneRemoteClient.online(this@MainActivity)
            }
            binding.phoneStatusText.text = when (on) {
                true -> getString(R.string.tv_phone_online)
                false -> getString(R.string.tv_phone_offline)
                else -> "手机 · 后端不可达"
            }
        }
    }

    private fun onAccept() {
        stateMachine.onEvent(CallEvent.Accept)

        // 用 USB UVC 作为本端视频源（没有摄像头则回退纯音频）
        val uvc = UvcCameraSource.get(this)
        if (uvc.hasDevice()) {
            CallMediaSession.setExternalVideoCapturer(uvc.createVideoCapturer())
            uvc.open()
            Log.i(tag, "通话使用 USB UVC 摄像头作为本端视频源")
        }

        // 被叫方：先建好 PeerConnection 并监听 Offer，再回 ACCEPT
        CallMediaSession.start(
            context = applicationContext,
            signaling = signalingClient,
            from = FeatureFlags.DEVICE_ID_TV,
            to = FeatureFlags.DEVICE_ID_PHONE,
            caller = false
        )

        signalingClient.send(SignalingMessage(
            type = MessageType.ACCEPT,
            from = FeatureFlags.DEVICE_ID_TV,
            to = FeatureFlags.DEVICE_ID_PHONE
        ))

        // 跳通话中界面（双画面 + 全屏切换 + 无摄像头占位）
        // 远程摄像头可用：MVP 阶段默认 true；后续 RING 信令里加 cameraAvailable 字段提取
        CallActivity.start(
            activity = this,
            remoteCamera = true,
            localCamera = localCameraAvailable,
            peerName = "手机"
        )
    }

    /**
     * Android 10+ 后台启动 Activity 默认被拦截；
     * 授予“显示悬浮窗”后系统会放行（isBgStartWhitelisted=true）。
     */
    private fun ensureOverlayPermission() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.M) return
        if (android.provider.Settings.canDrawOverlays(this)) {
            Log.i(tag, "悬浮窗权限已授予")
            return
        }
        try {
            startActivity(
                Intent(
                    android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:$packageName")
                )
            )
            Toast.makeText(this, "请允许“显示悬浮窗”，来电时才能自动弹出接听界面", Toast.LENGTH_LONG).show()
        } catch (t: Throwable) {
            Log.w(tag, "无法打开悬浮窗权限设置: ${t.message}")
        }
    }

    /**
     * 应用在后台时收到来电 → 把自己拉到前台，确保用户能看到接听界面。
     * Android 10+ 限制后台启动 Activity；本机（TV, Android 11）需要悬浮窗权限才能生效。
     */
    private fun bringToFrontForIncomingCall() {
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
            }
            startActivity(intent)
            Log.i(tag, "来电拉起界面")
        } catch (t: Throwable) {
            Log.w(tag, "来电拉起界面失败: ${t.message}")
        }
    }

    private fun updateSignalingStatusUI(state: ConnectionState) {
        val (text, color) = when (state) {
            ConnectionState.CONNECTED -> getString(R.string.tv_status_online) to R.color.tv_online
            ConnectionState.CONNECTING, ConnectionState.NETWORK_LOSS, ConnectionState.RECONNECTING ->
                getString(R.string.tv_status_connecting) to R.color.tv_primary
            ConnectionState.DISCONNECTED -> getString(R.string.tv_status_offline) to R.color.tv_offline
            else -> getString(R.string.tv_status_connecting) to R.color.tv_text_secondary
        }
        binding.signalingStatusText.text = "服务状态 · $text"
        binding.signalingStatusText.setTextColor(getColor(color))
    }

    private fun updateCallStateUI(state: CallState) {
        val text = when (state) {
            CallState.IDLE -> getString(R.string.tv_status_idle)
            CallState.CALLING -> getString(R.string.tv_calling_phone)
            CallState.CONNECTED -> getString(R.string.tv_status_connected)
            CallState.RINGING -> getString(R.string.tv_status_calling)
            else -> "…"
        }
        binding.callStateText.text = text

        // 呼叫操作区：仅空闲显示「呼叫手机」；呼叫中同位置互斥显示「取消」（hangupButton）
        binding.callGroup.visibility =
            if (state == CallState.IDLE) android.view.View.VISIBLE else android.view.View.GONE
        binding.cancelGroup.visibility =
            if (state == CallState.CALLING) android.view.View.VISIBLE else android.view.View.GONE

        if (state == CallState.IDLE) {
            tvIsCaller = false
            callerJumped = false
            callTimeoutJob?.cancel()
            callTimeoutJob = null
            refreshPhoneStatus()
        }
        // 主叫：收到手机 ACCEPT 进入 CONNECTED → 启动媒体并跳通话界面
        if (state == CallState.CONNECTED && tvIsCaller && !callerJumped) {
            startCallerMedia()
        }
    }

    override fun onResume() {
        super.onResume()
        // 每次 resume 重新探测 UVC（USB 设备可能热插拔）
        probeUvcCamera()
        // 设置页改了信令地址 → 回到首页立即重连
        if (::signalingClient.isInitialized && AppSettings.getSignalingUrl(this) != signalingUrl) {
            signalingClient.close()
            startSignaling()
        }
        // 回到首页刷新一次手机在线状态
        refreshPhoneStatus()
    }

    override fun onDestroy() {
        super.onDestroy()
        CallMediaSession.stop()
        // 不关闭共享客户端：连接由 SignalingService / 进程持有，保证后台仍能收到来电。
        // 只取消本页面的收集器与健康检查，避免 Activity 泄漏。
        scope.cancel()
    }
}
