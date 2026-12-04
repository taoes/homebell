package com.homebell.core.webrtc

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.homebell.core.config.FeatureFlags
import com.homebell.core.signaling.MessageType
import com.homebell.core.signaling.SignalingClient
import com.homebell.core.signaling.SignalingMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoCodecInfo
import org.webrtc.VideoEncoder
import org.webrtc.VideoEncoderFactory
import org.webrtc.VideoSink
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ============================================================
 * CallMediaSession — 真实 WebRTC 1:1 P2P 媒体会话（手机 ↔ TV）。
 *
 * 链路：
 *   Phone(Camera2 采集 + 麦克风) ──SDP/ICE(经后端信令)── TV(解码 + 播放)
 *
 * 与后端协议（backend MessageRouter 已支持）：
 *   SDP_OFFER       payload: { sdp, sdpType }
 *   SDP_ANSWER      payload: { sdp, sdpType }
 *   ICE_CANDIDATE   payload: { candidate, sdpMid, sdpMLineIndex }
 *
 * 设计约束：
 *   - 全局单会话（这套系统只有 phone/tv 两台设备）
 *   - start()/stop() 可在主线程调用，内部渲染操作统一切主线程
 *   - 相机会话在 MainActivity 解绑 CameraX 之后才能启动（否则相机占用）
 *   - 渲染器由 Activity 自己 init/release，本类只负责 addSink/removeSink
 * ============================================================
 */
object CallMediaSession {

    private const val TAG = "CallMediaSession"
    private const val STREAM_ID = "homebell-stream"

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var running = false
    @Volatile private var lastError: String? = null

    private var appContext: Context? = null
    private var client: SignalingClient? = null
    private var fromId: String = ""
    private var toId: String = ""
    private var isCaller = false
    private var scope: CoroutineScope? = null

    private var factory: PeerConnectionFactory? = null
    private var eglBase: EglBase? = null
    private var peerConnection: PeerConnection? = null

    private var videoCapturer: VideoCapturer? = null
    /** 外部采集器（电视端 USB UVC），由 App 在 start() 前注入。 */
    private var externalVideoCapturer: VideoCapturer? = null
    @Volatile private var usingFrontCamera = true
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var localVideoSource: VideoSource? = null
    private var localVideoTrack: VideoTrack? = null
    private var localAudioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null

    private var remoteVideoTrack: VideoTrack? = null

    private var localRenderer: VideoSink? = null
    private var remoteRenderer: VideoSink? = null

    private val pendingCandidates = mutableListOf<IceCandidate>()
    private var remoteDescSet = false
    private var answerSent = false

    private val factoryInitialized = AtomicBoolean(false)

    private val _remoteVideoAvailable = MutableStateFlow(false)
    val remoteVideoAvailable: StateFlow<Boolean> = _remoteVideoAvailable.asStateFlow()

    // ==================== 音频路由（免提 / 听筒） ====================

    private var audioManager: AudioManager? = null
    private var savedAudioMode = AudioManager.MODE_NORMAL
    private var savedSpeakerOn = false
    private var focusRequest: Any? = null   // AudioFocusRequest (API 26+)

    /** 免提（扬声器外放）状态 — 手机端通话界面观察此流更新按钮高亮。 */
    private val _speakerphoneOn = MutableStateFlow(true)
    val speakerphoneOn: StateFlow<Boolean> = _speakerphoneOn.asStateFlow()

    /**
     * 切换免提。true = 扬声器外放，false = 听筒。
     * 仅在通话进行中（startAudioRoute 之后）生效。
     */
    fun setSpeakerphoneEnabled(enabled: Boolean) {
        _speakerphoneOn.value = enabled
        try {
            audioManager?.setSpeakerphoneOn(enabled)
            Log.i(TAG, "音频路由 → ${if (enabled) "免提(扬声器)" else "听筒"}")
        } catch (e: Throwable) {
            Log.w(TAG, "setSpeakerphoneOn 失败: ${e.message}")
        }
    }

    /**
     * 通话音频路由初始化：
     *   1. MODE_IN_COMMUNICATION — 进入通话模式，音频走通话链路（回声消除生效的前提）
     *   2. 申请通话音频焦点 — 压低媒体音量，保证对方声音清晰
     *   3. 默认免提（视频通话惯例），可由 setSpeakerphoneEnabled 切换
     */
    private fun startAudioRoute(ctx: Context) {
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            audioManager = am
            savedAudioMode = am.mode
            savedSpeakerOn = am.isSpeakerphoneOn
            am.mode = AudioManager.MODE_IN_COMMUNICATION

            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(attrs)
                    .setWillPauseWhenDucked(false)
                    .setOnAudioFocusChangeListener { change ->
                        Log.d(TAG, "音频焦点变化: $change")
                    }
                    .build()
                am.requestAudioFocus(req)
                focusRequest = req
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(
                    null,
                    AudioManager.STREAM_VOICE_CALL,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                )
            }

            am.setSpeakerphoneOn(_speakerphoneOn.value)
            Log.i(TAG, "音频路由已就绪 mode=IN_COMMUNICATION speaker=${_speakerphoneOn.value}")
        } catch (e: Throwable) {
            Log.w(TAG, "startAudioRoute 失败（不影响通话）: ${e.message}")
        }
    }

    /** 释放音频路由：放弃焦点、恢复通话前的模式与扬声器状态。 */
    private fun stopAudioRoute() {
        val am = audioManager ?: return
        audioManager = null
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                (focusRequest as? AudioFocusRequest)?.let { am.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(null)
            }
            focusRequest = null
            am.setSpeakerphoneOn(savedSpeakerOn)
            am.mode = savedAudioMode
            Log.i(TAG, "音频路由已释放")
        } catch (e: Throwable) {
            Log.w(TAG, "stopAudioRoute 失败: ${e.message}")
        }
    }

    /**
     * 渲染器必须用这个 EGL Context 初始化（共享上下文）。
     * WebRTC 的视频帧是纹理帧，独立 EGL 上下文采样会得到全黑。
     */
    val eglContext: EglBase.Context? get() = eglBase?.eglBaseContext

    val isActive: Boolean get() = running
    val hasLocalVideo: Boolean get() = localVideoTrack != null
    fun getLastError(): String? = lastError

    /**
     * 注入外部视频采集器（电视端 USB UVC）。
     * 必须在 start() 之前调用；传 null 表示回退到 Camera2。
     */
    fun setExternalVideoCapturer(capturer: VideoCapturer?) {
        externalVideoCapturer = capturer
    }

    /**
     * 开始一次媒体会话。
     *
     * @param caller true = 手机主叫（采集并发送 Offer）；false = TV 被叫（等 Offer 后回 Answer）
     */
    @Synchronized
    fun start(context: Context, signaling: SignalingClient, from: String, to: String, caller: Boolean) {
        if (running) {
            Log.i(TAG, "start() 忽略 — 已有活跃会话")
            return
        }
        appContext = context.applicationContext
        client = signaling
        fromId = from
        toId = to
        isCaller = caller
        running = true
        lastError = null
        remoteDescSet = false
        answerSent = false
        pendingCandidates.clear()
        _remoteVideoAvailable.value = false

        try {
            initFactory()
            createPeerConnectionInternal()

            // 两端都尝试采集：手机发视频+音频；TV 有麦克风就发音频（有内置摄像头则发视频）
            attachLocalMedia()
            appContext?.let { startAudioRoute(it) }
            if (caller) createOffer()

            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { s ->
                s.launch {
                    signaling.incomingMessages.collect { msg -> onSignal(msg) }
                }
            }
            Log.i(TAG, "会话启动 caller=$caller from=$from to=$to")
        } catch (e: Throwable) {
            lastError = e.message ?: e.javaClass.simpleName
            Log.e(TAG, "会话启动失败: ${e.message}", e)
            stop()
        }
    }

    /** 结束媒体会话，释放所有 WebRTC 资源。 */
    fun stop() {
        if (!running && peerConnection == null && factory == null) return
        running = false
        scope?.cancel()
        scope = null

        val cleanup = Runnable {
            stopAudioRoute()
            _speakerphoneOn.value = true   // 下次通话默认免提
            try { localRenderer?.let { localVideoTrack?.removeSink(it) } } catch (_: Throwable) {}
            try { remoteRenderer?.let { remoteVideoTrack?.removeSink(it) } } catch (_: Throwable) {}
            localRenderer = null
            remoteRenderer = null
            remoteVideoTrack = null
            _remoteVideoAvailable.value = false

            try { videoCapturer?.stopCapture() } catch (_: Throwable) {}
            try { videoCapturer?.dispose() } catch (_: Throwable) {}
            videoCapturer = null
            try { surfaceTextureHelper?.dispose() } catch (_: Throwable) {}
            surfaceTextureHelper = null

            try { localVideoTrack?.dispose() } catch (_: Throwable) {}
            localVideoTrack = null
            try { localAudioTrack?.dispose() } catch (_: Throwable) {}
            localAudioTrack = null
            try { localVideoSource?.dispose() } catch (_: Throwable) {}
            localVideoSource = null
            try { localAudioSource?.dispose() } catch (_: Throwable) {}
            localAudioSource = null

            try { peerConnection?.close() } catch (_: Throwable) {}
            try { peerConnection?.dispose() } catch (_: Throwable) {}
            peerConnection = null

            try { factory?.dispose() } catch (_: Throwable) {}
            factory = null
            try { eglBase?.release() } catch (_: Throwable) {}
            eglBase = null

            pendingCandidates.clear()
            remoteDescSet = false
            answerSent = false
            externalVideoCapturer = null
            Log.i(TAG, "会话已释放")
        }

        if (Looper.myLooper() == Looper.getMainLooper()) cleanup.run() else mainHandler.post(cleanup)
    }

    // ==================== 渲染器绑定（Activity 调用） ====================

    fun attachRenderers(local: VideoSink?, remote: VideoSink?) {
        mainHandler.post {
            if (local !== localRenderer) {
                localRenderer?.let { old -> try { localVideoTrack?.removeSink(old) } catch (_: Throwable) {} }
                localRenderer = local
                local?.let { r -> localVideoTrack?.let { t -> try { t.addSink(r) } catch (_: Throwable) {} } }
            }
            if (remote !== remoteRenderer) {
                remoteRenderer?.let { old -> try { remoteVideoTrack?.removeSink(old) } catch (_: Throwable) {} }
                remoteRenderer = remote
                remote?.let { r -> remoteVideoTrack?.let { t -> try { t.addSink(r) } catch (_: Throwable) {} } }
            }
        }
    }

    fun detachRenderers(local: VideoSink?, remote: VideoSink?) {
        mainHandler.post {
            try { local?.let { localVideoTrack?.removeSink(it) } } catch (_: Throwable) {}
            try { remote?.let { remoteVideoTrack?.removeSink(it) } } catch (_: Throwable) {}
            if (localRenderer === local) localRenderer = null
            if (remoteRenderer === remote) remoteRenderer = null
        }
    }

    // ==================== 内部：初始化 ====================

    private fun initFactory() {
        val ctx = appContext ?: throw IllegalStateException("context 未初始化")

        if (factoryInitialized.compareAndSet(false, true)) {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(ctx)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
            )
        }

        val root = EglBase.create()
        eglBase = root
        // TV 端（MStar 方案）H.264 硬解输出花屏/黑屏，强制 VP8 走 libvpx 软解
        val encoderFactory = Vp8OnlyEncoderFactory(
            DefaultVideoEncoderFactory(root.eglBaseContext, true, false)
        )
        val decoderFactory = DefaultVideoDecoderFactory(root.eglBaseContext)
        factory = PeerConnectionFactory.builder()
            .setOptions(PeerConnectionFactory.Options())
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()
    }

    private fun createPeerConnectionInternal() {
        val iceServers = FeatureFlags.STUN_URLS.map { url ->
            PeerConnection.IceServer.builder(url).createIceServer()
        }
        val config = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            iceTransportsType = PeerConnection.IceTransportsType.ALL
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }
        peerConnection = factory?.createPeerConnection(config, peerObserver)
            ?: throw IllegalStateException("PeerConnection 创建失败")
    }

    // ==================== 内部：本地采集 ====================

    private fun attachLocalMedia() {
        val f = factory ?: return
        val ctx = appContext ?: return

        // 音频（麦克风）— 没有 RECORD_AUDIO 权限时不要建轨道，避免底层反复报错
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "无 RECORD_AUDIO 权限 — 本端不上行音频")
        } else {
            try {
                val source = f.createAudioSource(MediaConstraints())
                val track = f.createAudioTrack("homebell-audio", source)
                localAudioSource = source
                localAudioTrack = track
                peerConnection?.addTrack(track, listOf(STREAM_ID))
                Log.i(TAG, "本端音频轨道已添加")
            } catch (e: Throwable) {
                Log.w(TAG, "音频轨道创建失败: ${e.message}")
            }
        }

        // 外部采集器（电视端 USB UVC）优先：USB 授权与取流由 UvcCameraSource 负责
        val external = externalVideoCapturer
        if (external != null) {
            try {
                val helper = SurfaceTextureHelper.create("HomeBell-UvcCapture", eglBase?.eglBaseContext)
                val source = f.createVideoSource(false)
                external.initialize(helper, ctx, source.capturerObserver)
                external.startCapture(1280, 720, 30)

                val track = f.createVideoTrack("homebell-video", source)
                videoCapturer = external
                surfaceTextureHelper = helper
                localVideoSource = source
                localVideoTrack = track
                peerConnection?.addTrack(track, listOf(STREAM_ID))
                mainHandler.post { localRenderer?.let { r -> try { track.addSink(r) } catch (_: Throwable) {} } }
                Log.i(TAG, "本端视频轨道已添加（USB UVC 外部采集器）")
            } catch (e: Throwable) {
                Log.w(TAG, "UVC 视频轨道创建失败（降级纯音频）: ${e.message}")
            }
            return
        }

        // 摄像头权限检查
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "无 CAMERA 权限 — 本端不上行视频")
            return
        }

        // 视频（Camera2 前后摄像头优先）
        try {
            if (!Camera2Enumerator.isSupported(ctx)) {
                Log.w(TAG, "Camera2 不可用 — 纯音频通话")
                return
            }
            val enumerator = Camera2Enumerator(ctx)
            val deviceName = enumerator.deviceNames.firstOrNull { enumerator.isFrontFacing(it) }
                ?: enumerator.deviceNames.firstOrNull()
            if (deviceName == null) {
                Log.w(TAG, "无摄像头 — 纯音频通话")
                return
            }
            val capturer = enumerator.createCapturer(deviceName, null)
            if (capturer == null) {
                Log.w(TAG, "CameraCapturer 创建失败 — 纯音频通话")
                return
            }
            val helper = SurfaceTextureHelper.create("HomeBell-Capture", eglBase?.eglBaseContext)
            val source = f.createVideoSource(capturer.isScreencast)
            capturer.initialize(helper, ctx, source.capturerObserver)
            // TV 端 VP8 软解，540p 足够且更稳
            capturer.startCapture(960, 540, 24)

            val track = f.createVideoTrack("homebell-video", source)
            videoCapturer = capturer
            usingFrontCamera = enumerator.isFrontFacing(deviceName)
            surfaceTextureHelper = helper
            localVideoSource = source
            localVideoTrack = track
            peerConnection?.addTrack(track, listOf(STREAM_ID))
            mainHandler.post { localRenderer?.let { r -> try { track.addSink(r) } catch (_: Throwable) {} } }
            Log.i(TAG, "本端视频轨道已添加 device=$deviceName 960x540@24 VP8")
        } catch (e: Throwable) {
            Log.w(TAG, "视频采集启动失败（降级纯音频）: ${e.message}")
        }
    }

    /**
     * 切换前后摄像头（通话中）。
     * 复用同一个 VideoSource / SurfaceTextureHelper，只替换 CameraCapturer，
     * 因此不需要重新协商 SDP。
     *
     * @param onSwitched 切换完成后回调，参数为是否前置摄像头（用于更新镜像）
     */
    fun switchCamera(onSwitched: ((Boolean) -> Unit)? = null) {
        if (!running) {
            Log.w(TAG, "switchCamera 忽略 — 会话未运行")
            return
        }
        val ctx = appContext ?: return
        if (videoCapturer !is CameraVideoCapturer) {
            Log.i(TAG, "switchCamera 忽略 — 当前为外部采集器（USB UVC）")
            return
        }
        val source = localVideoSource ?: run {
            Log.w(TAG, "switchCamera 忽略 — 无本地视频源")
            return
        }
        val helper = surfaceTextureHelper ?: return

        mainHandler.post {
            try {
                if (!Camera2Enumerator.isSupported(ctx)) {
                    Log.w(TAG, "switchCamera 忽略 — Camera2 不可用")
                    return@post
                }
                val enumerator = Camera2Enumerator(ctx)
                val targetFront = !usingFrontCamera
                val deviceName = enumerator.deviceNames.firstOrNull { name ->
                    if (targetFront) enumerator.isFrontFacing(name) else enumerator.isBackFacing(name)
                }
                if (deviceName == null) {
                    Log.w(TAG, "switchCamera 失败 — 没有另一个摄像头")
                    return@post
                }
                val newCapturer = enumerator.createCapturer(deviceName, null) ?: return@post

                try { videoCapturer?.stopCapture() } catch (_: Throwable) {}
                try { videoCapturer?.dispose() } catch (_: Throwable) {}

                videoCapturer = newCapturer
                newCapturer.initialize(helper, ctx, source.capturerObserver)
                newCapturer.startCapture(960, 540, 24)
                usingFrontCamera = targetFront
                Log.i(TAG, "已切换摄像头 → $deviceName front=$targetFront")
                onSwitched?.invoke(targetFront)
            } catch (e: Throwable) {
                Log.w(TAG, "switchCamera 异常: ${e.message}")
            }
        }
    }

    // ==================== 内部：SDP / ICE ====================

    private fun sdpConstraints(): MediaConstraints = MediaConstraints().apply {
        mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
        mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"))
    }

    private fun createOffer() {
        val pc = peerConnection ?: return
        pc.createOffer(object : SdpObserverAdapter() {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                if (sdp == null || pc !== peerConnection) return
                pc.setLocalDescription(object : SdpObserverAdapter() {
                    override fun onSetSuccess() { Log.d(TAG, "本端 Offer 已设置") }
                    override fun onSetFailure(error: String?) { Log.w(TAG, "setLocalDescription(offer) 失败: $error") }
                }, sdp)
                sendSignal(MessageType.SDP_OFFER, mapOf("sdp" to sdp.description, "sdpType" to "offer"))
                Log.i(TAG, "已发送 SDP_OFFER（${sdp.description.length} bytes）")
            }

            override fun onCreateFailure(error: String?) {
                Log.e(TAG, "createOffer 失败: $error")
            }
        }, sdpConstraints())
    }

    private fun createAnswer() {
        val pc = peerConnection ?: return
        if (answerSent) return
        pc.createAnswer(object : SdpObserverAdapter() {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                if (sdp == null || pc !== peerConnection) return
                answerSent = true
                pc.setLocalDescription(object : SdpObserverAdapter() {
                    override fun onSetSuccess() { Log.d(TAG, "本端 Answer 已设置") }
                    override fun onSetFailure(error: String?) { Log.w(TAG, "setLocalDescription(answer) 失败: $error") }
                }, sdp)
                sendSignal(MessageType.SDP_ANSWER, mapOf("sdp" to sdp.description, "sdpType" to "answer"))
                Log.i(TAG, "已发送 SDP_ANSWER（${sdp.description.length} bytes）")
            }

            override fun onCreateFailure(error: String?) {
                Log.e(TAG, "createAnswer 失败: $error")
            }
        }, sdpConstraints())
    }

    private fun onSignal(msg: SignalingMessage?) {
        if (msg == null || !running) return
        if (msg.from == fromId) return
        when (msg.type) {
            MessageType.SDP_OFFER -> if (!isCaller) handleRemoteOffer(msg)
            MessageType.SDP_ANSWER -> if (isCaller) handleRemoteAnswer(msg)
            MessageType.ICE_CANDIDATE -> handleRemoteCandidate(msg)
            else -> Unit
        }
    }

    private fun handleRemoteOffer(msg: SignalingMessage) {
        val pc = peerConnection ?: return
        if (remoteDescSet) return
        val sdp = msg.payload["sdp"] as? String ?: run {
            Log.w(TAG, "SDP_OFFER 缺少 sdp 字段")
            return
        }
        val desc = SessionDescription(SessionDescription.Type.OFFER, sdp)
        pc.setRemoteDescription(object : SdpObserverAdapter() {
            override fun onSetSuccess() {
                remoteDescSet = true
                Log.i(TAG, "远端 Offer 已设置，开始回 Answer")
                flushPendingCandidates()
                createAnswer()
            }

            override fun onSetFailure(error: String?) {
                Log.e(TAG, "setRemoteDescription(offer) 失败: $error")
            }
        }, desc)
    }

    private fun handleRemoteAnswer(msg: SignalingMessage) {
        val pc = peerConnection ?: return
        if (remoteDescSet) return
        val sdp = msg.payload["sdp"] as? String ?: run {
            Log.w(TAG, "SDP_ANSWER 缺少 sdp 字段")
            return
        }
        val desc = SessionDescription(SessionDescription.Type.ANSWER, sdp)
        pc.setRemoteDescription(object : SdpObserverAdapter() {
            override fun onSetSuccess() {
                remoteDescSet = true
                Log.i(TAG, "远端 Answer 已设置")
                flushPendingCandidates()
            }

            override fun onSetFailure(error: String?) {
                Log.e(TAG, "setRemoteDescription(answer) 失败: $error")
            }
        }, desc)
    }

    private fun handleRemoteCandidate(msg: SignalingMessage) {
        val pc = peerConnection ?: return
        val candidate = msg.payload["candidate"] as? String ?: return
        if (candidate.isBlank()) return
        val mid = msg.payload["sdpMid"] as? String ?: ""
        val index = (msg.payload["sdpMLineIndex"] as? Number)?.toInt() ?: 0
        val ice = IceCandidate(mid, index, candidate)
        if (remoteDescSet) {
            pc.addIceCandidate(ice)
        } else {
            pendingCandidates.add(ice)
        }
    }

    private fun flushPendingCandidates() {
        val pc = peerConnection ?: return
        if (pendingCandidates.isEmpty()) return
        Log.d(TAG, "补齐 ${pendingCandidates.size} 个待处理 ICE Candidate")
        pendingCandidates.forEach { pc.addIceCandidate(it) }
        pendingCandidates.clear()
    }

    private fun sendSignal(type: MessageType, payload: Map<String, Any>) {
        val c = client ?: return
        c.send(SignalingMessage(type = type, from = fromId, to = toId, payload = payload))
    }

    // ==================== 内部：远端轨道 ====================

    private fun attachRemoteTrack(track: MediaStreamTrack?) {
        when (track) {
            is VideoTrack -> {
                Log.i(TAG, "远端视频轨道到达 id=${track.id()}")
                remoteVideoTrack = track
                track.setEnabled(true)
                mainHandler.post {
                    remoteRenderer?.let { r -> try { track.addSink(r) } catch (_: Throwable) {} }
                    _remoteVideoAvailable.value = true
                }
            }

            is AudioTrack -> {
                Log.i(TAG, "远端音频轨道到达 id=${track.id()}")
                track.setEnabled(true)
            }

            else -> Unit
        }
    }

    // ==================== PeerConnection 回调 ====================

    private val peerObserver = object : PeerConnection.Observer {
        override fun onSignalingChange(newState: PeerConnection.SignalingState?) {
            Log.d(TAG, "onSignalingChange=$newState")
        }

        override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
            Log.i(TAG, "onIceConnectionChange=$newState")
        }

        override fun onIceConnectionReceivingChange(receiving: Boolean) {
            Log.d(TAG, "onIceConnectionReceivingChange=$receiving")
        }

        override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) {
            Log.d(TAG, "onIceGatheringChange=$newState")
        }

        override fun onIceCandidate(candidate: IceCandidate?) {
            candidate ?: return
            sendSignal(
                MessageType.ICE_CANDIDATE,
                mapOf(
                    "candidate" to candidate.sdp,
                    "sdpMid" to (candidate.sdpMid ?: ""),
                    "sdpMLineIndex" to candidate.sdpMLineIndex
                )
            )
        }

        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {
            Log.d(TAG, "onIceCandidatesRemoved=${candidates?.size ?: 0}")
        }

        override fun onAddStream(stream: MediaStream?) {
            Log.d(TAG, "onAddStream=${stream?.id}")
        }

        override fun onRemoveStream(stream: MediaStream?) {
            Log.d(TAG, "onRemoveStream=${stream?.id}")
        }

        override fun onDataChannel(dataChannel: DataChannel?) = Unit

        override fun onRenegotiationNeeded() {
            Log.d(TAG, "onRenegotiationNeeded")
        }

        override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {
            attachRemoteTrack(receiver?.track())
        }

        override fun onTrack(transceiver: RtpTransceiver?) {
            attachRemoteTrack(transceiver?.receiver?.track())
        }
    }

    // ==================== SdpObserver 空实现基类 ====================

    private open class SdpObserverAdapter : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription?) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String?) = Unit
        override fun onSetFailure(error: String?) = Unit
    }

    /** 只暴露 VP8，避免与部分 Android TV 的 H.264 硬件解码器不兼容。 */
    private class Vp8OnlyEncoderFactory(
        private val delegate: VideoEncoderFactory
    ) : VideoEncoderFactory {
        override fun createEncoder(info: VideoCodecInfo): VideoEncoder? =
            if (info.name.equals("VP8", ignoreCase = true)) delegate.createEncoder(info) else null

        override fun getSupportedCodecs(): Array<VideoCodecInfo> =
            delegate.supportedCodecs.filter { it.name.equals("VP8", ignoreCase = true) }.toTypedArray()
    }
}
