package com.homebell.mobile.call

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.Lifecycle
import com.homebell.core.config.AppSettings
import com.homebell.core.config.FeatureFlags
import com.homebell.core.signaling.MessageType
import com.homebell.core.signaling.SignalingClient
import com.homebell.core.signaling.SignalingMessage
import com.homebell.core.state.CallEvent
import com.homebell.core.state.CallState
import com.homebell.core.state.CallStateMachine
import com.homebell.core.webrtc.CallMediaSession
import com.homebell.mobile.ui.CallScreen
import com.homebell.mobile.ui.IncomingCallActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * =======================================================
 * PhoneCallManager — 手机端通话流程的唯一所有者（进程内单例）。
 *
 * 为什么存在：
 *   TV 可以向手机发起通话，此时手机 App 可能在后台甚至界面上没有
 *   任何 Activity。呼叫状态机、信令监听、媒体启动、来电界面/通知
 *   的调度不能放在 MainActivity 里（它可能不存在）。本对象由
 *   MainActivity 与 SignalingService 共同 attach，逻辑集中一处。
 *
 * 呼叫方向：
 *   - 主叫（phone→tv）：startOutgoingCall() → CALLING → 收到 ACCEPT → CONNECTED
 *   - 被叫（tv→phone）：收到 RING → RINGING → 用户接听 acceptIncoming() → CONNECTED
 *   CONNECTED 时按方向决定 CallMediaSession 的 caller 标志：
 *   主叫 = 本端发 SDP_OFFER（caller=true），被叫 = 等对端 Offer 回 Answer（caller=false）。
 * =======================================================
 */
object PhoneCallManager {

    private const val TAG = "PhoneCallManager"

    /** 主叫呼叫超时（秒）— TV 未接听自动挂断 */
    private const val OUTGOING_TIMEOUT_S = 30_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val stateMachine = CallStateMachine()
    val state: StateFlow<CallState> = stateMachine.state

    private var appContext: Context? = null
    private var signaling: SignalingClient? = null
    private var signalingUrl: String? = null
    private var attached = false
    private var msgJob: Job? = null
    private var hangupJob: Job? = null

    /** true = 本次通话由 TV 发起（本端是被叫） */
    @Volatile private var incomingCall = false

    private var callScreenShown = false
    private var timeoutJob: Job? = null

    /** MainActivity / SignalingService 启动时调用 — 幂等。 */
    fun attach(context: Context) {
        appContext = context.applicationContext
        val ctx = appContext ?: return
        if (attached) {
            rebindIfNeeded(ctx)
            return
        }
        attached = true

        // 挂断事件（本端主动 / 对端 HANGUP）→ 释放媒体 + 回 IDLE
        hangupJob = scope.launch {
            SignalingClient.hangupSignal.collect {
                CallMediaSession.stop()
                stateMachine.onEvent(CallEvent.IncomingHangup)
                if (stateMachine.state.value == CallState.HANGING_UP) {
                    stateMachine.onEvent(CallEvent.Hangup)
                }
            }
        }

        // 状态 → 界面调度
        scope.launch {
            stateMachine.state.collect { s ->
                when (s) {
                    CallState.CONNECTED -> onConnected(ctx)
                    CallState.IDLE -> {
                        callScreenShown = false
                        incomingCall = false
                        timeoutJob?.cancel()
                        timeoutJob = null
                        IncomingCallNotifier.dismiss(ctx)
                    }
                    CallState.CALLING -> startOutgoingTimeout()
                    else -> Unit
                }
            }
        }

        rebindIfNeeded(ctx)
        Log.i(TAG, "attach 完成")
    }

    /**
     * 信令地址变化（设置页修改）→ 重建共享客户端并重新挂接消息收集器。
     * getOrCreate 会关闭旧连接，保证进程内始终单例。
     */
    private fun rebindIfNeeded(context: Context) {
        val url = AppSettings.getSignalingUrl(context)
        if (signaling != null && signalingUrl == url) return
        signalingUrl = url
        val client = SignalingClient.getOrCreate(
            deviceId = FeatureFlags.DEVICE_ID_PHONE,
            url = url
        )
        signaling = client
        scope.launch { client.connect() }

        msgJob?.cancel()
        msgJob = scope.launch {
            client.incomingMessages.collect { msg ->
                when (msg.type) {
                    MessageType.RING -> onIncomingRing(context)
                    MessageType.ACCEPT -> stateMachine.onEvent(CallEvent.IncomingAccept)
                    MessageType.REJECT -> {
                        Log.i(TAG, "对端拒绝来电")
                        stateMachine.onEvent(CallEvent.IncomingReject)
                    }
                    MessageType.HANGUP -> stateMachine.onEvent(CallEvent.IncomingHangup)
                    else -> Unit
                }
            }
        }
        Log.i(TAG, "已绑定信令客户端 url=$url")
    }

    // ==================== 对外操作 ====================

    /** 主叫：向 TV 发起通话。 */
    fun startOutgoingCall() {
        if (stateMachine.state.value != CallState.IDLE) {
            Log.d(TAG, "startOutgoingCall 忽略 — 状态 ${stateMachine.state.value}")
            return
        }
        incomingCall = false
        stateMachine.onEvent(CallEvent.Call)
        signaling?.send(SignalingMessage(
            type = MessageType.CALL,
            from = FeatureFlags.DEVICE_ID_PHONE,
            to = FeatureFlags.DEVICE_ID_TV
        ))
        Log.i(TAG, "CALL → tv 已发送")
    }

    /** 被叫：接听 TV 来电。 */
    fun acceptIncoming() {
        if (stateMachine.state.value != CallState.RINGING) {
            Log.d(TAG, "acceptIncoming 忽略 — 状态 ${stateMachine.state.value}")
            return
        }
        stateMachine.onEvent(CallEvent.Accept)   // RINGING → CONNECTED → onConnected()
    }

    /** 被叫：拒绝 TV 来电。 */
    fun rejectIncoming() {
        if (stateMachine.state.value != CallState.RINGING) return
        signaling?.send(SignalingMessage(
            type = MessageType.REJECT,
            from = FeatureFlags.DEVICE_ID_PHONE,
            to = FeatureFlags.DEVICE_ID_TV
        ))
        stateMachine.onEvent(CallEvent.Reject)
        IncomingCallNotifier.dismiss(appContext)
        Log.i(TAG, "已拒绝 TV 来电")
    }

    /** 挂断 / 取消呼叫。 */
    fun hangup() {
        signaling?.requestHangup(FeatureFlags.DEVICE_ID_PHONE, FeatureFlags.DEVICE_ID_TV)
    }

    /** 保活服务健康检查：连接断开则重连。 */
    fun ensureConnected() {
        val client = signaling ?: return
        val s = client.connectionState.value
        if (s == com.homebell.core.signaling.ConnectionState.DISCONNECTED ||
            s == com.homebell.core.signaling.ConnectionState.FAILED
        ) {
            Log.i(TAG, "健康检查：连接未建立，尝试重连")
            client.connect()
        }
    }

    // ==================== 内部 ====================

    /** 收到 TV 来电：进入 RINGING，弹来电界面（前台直接拉起，后台走全屏通知）。 */
    private fun onIncomingRing(ctx: Context) {
        incomingCall = true
        stateMachine.onEvent(CallEvent.IncomingRing)
        IncomingCallNotifier.show(ctx)
        if (isAppForeground()) {
            launchIncomingUI(ctx)
        } else {
            // 后台：通知的全屏 intent 负责拉起；同时尝试直接启动（部分 ROM 允许）
            try { launchIncomingUI(ctx) } catch (t: Throwable) {
                Log.w(TAG, "后台直接拉起来电界面失败（依赖全屏通知）: ${t.message}")
            }
        }
    }

    private fun isAppForeground(): Boolean = try {
        ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    } catch (t: Throwable) {
        false
    }

    private fun launchIncomingUI(ctx: Context) {
        ctx.startActivity(Intent(ctx, IncomingCallActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        })
    }

    /** CONNECTED：按方向启动媒体 + 打开通话界面。 */
    private fun onConnected(ctx: Context) {
        IncomingCallNotifier.dismiss(ctx)
        if (callScreenShown) return
        callScreenShown = true
        timeoutJob?.cancel()
        timeoutJob = null

        val client = signaling ?: SignalingClient.active ?: run {
            Log.w(TAG, "媒体会话未启动 — SignalingClient 不可用")
            return
        }
        // 稍等 CameraX 释放相机（MainActivity 停止 / 解绑需要时间），避免抢占失败
        scope.launch {
            delay(400)
            CallMediaSession.start(
                context = ctx,
                signaling = client,
                from = FeatureFlags.DEVICE_ID_PHONE,
                to = FeatureFlags.DEVICE_ID_TV,
                caller = !incomingCall
            )
            if (incomingCall) {
                client.send(SignalingMessage(
                    type = MessageType.ACCEPT,
                    from = FeatureFlags.DEVICE_ID_PHONE,
                    to = FeatureFlags.DEVICE_ID_TV
                ))
                Log.i(TAG, "ACCEPT → tv 已发送（被叫接通）")
            }
            ctx.startActivity(Intent(ctx, CallScreen::class.java).apply {
                putExtra(CallScreen.EXTRA_LOCAL_CAMERA_AVAILABLE, true)
                putExtra(CallScreen.EXTRA_REMOTE_CAMERA_AVAILABLE, true)
                putExtra(CallScreen.EXTRA_PEER_NAME, "TV")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            })
        }
    }

    /** 主叫超时：TV 一直不应答 → 自动挂断回 IDLE。 */
    private fun startOutgoingTimeout() {
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(OUTGOING_TIMEOUT_S)
            if (stateMachine.state.value == CallState.CALLING) {
                Log.i(TAG, "呼叫超时未接听 → 自动挂断")
                hangup()
            }
        }
    }
}
