package com.homebell.core.signaling

import android.util.Log
import com.homebell.core.config.FeatureFlags
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

/**
 * =======================================================
 * SignalingClient — OkHttp WebSocket wrapper.
 *
 * Responsibilities:
 *   1. Connect to signaling server (FeatureFlags.SIGNALING_SERVER_URL)
 *   2. Send REGISTER immediately on connect (with localIp/publicIp)
 *   3. Heartbeat every 20s (configurable)
 *   4. Auto-reconnect with exponential backoff
 *   5. Emit incoming messages as Flow for state machine consumption
 *
 * ==== Exponential Backoff Strategy ====
 *   Attempt 1 → delay 1s
 *   Attempt 2 → delay 2s
 *   Attempt 3 → delay 4s
 *   Attempt 4 → delay 8s
 *   Attempt 5 → delay 16s
 *   Attempt N → delay min(30s, 2^(N-1))
 *
 *   ==== Backoff Reset Triggers ====
 *   - On successful CONNECT → reset counter to 0
 *   - On network change (called externally via onNetworkChanged()) → reset + immediate reconnect
 *
 * ==== Thread-safety ====
 *   OkHttp WebSocket callbacks run on OkHttp's dispatcher thread.
 *   All UI-facing state flows are MutableStateFlow (thread-safe).
 *   messageFlow is backed by Channel internally (thread-safe send/receive).
 *
 * ==== Pitfalls (annotated in code) ====
 *   - OkHttp WebSocket CANNOT be reused after closing — create NEW instance each connect()
 *   - onFailure is called BEFORE onClosed — don't double-handle
 *   - Heartbeat must be on a separate coroutine that checks isActive before sending
 *   - Don't do heavy work in WebSocketListener callbacks
 *
 * =======================================================
 */
class SignalingClient(
    private val deviceId: String,     // "phone" or "tv"
    private val url: String = FeatureFlags.SIGNALING_SERVER_URL,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    private val tag = "SignalingClient[$deviceId]"

    init {
        active = this
    }

    // ==================== State Flows ====================
    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private fun setState(state: ConnectionState) {
        _connectionState.value = state
        _sharedState.value = state
    }

    /**
     * ⚠️ 必须用 SharedFlow（带缓冲），不能用 StateFlow：
     * SDP_OFFER 后紧跟几十条 ICE_CANDIDATE，StateFlow 会合并只保留最新值，
     * 导致 Offer/Answer 被 ICE 挤掉 —— 表现为“接通后没有视频”。
     */
    private val _incomingMessages = MutableSharedFlow<SignalingMessage>(
        replay = 0,
        extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val incomingMessages: SharedFlow<SignalingMessage> = _incomingMessages.asSharedFlow()

    // ==================== Internal State ====================
    private var webSocket: WebSocket? = null
    private var reconnectAttempt = 0
    private var heartbeatJob: kotlinx.coroutines.Job? = null
    private var reconnectJob: kotlinx.coroutines.Job? = null
    private var closed = false

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MINUTES)        // WebSocket has no read timeout
        .writeTimeout(10, TimeUnit.SECONDS)
        .pingInterval(0, TimeUnit.SECONDS)        // We handle heartbeat ourselves
        .build()

    companion object JsonParser {
        // 全局最近一次连接状态（设置页等无 SignalingClient 的界面用它展示服务状态）
        private val _sharedState = MutableStateFlow(ConnectionState.DISCONNECTED)
        val sharedState: StateFlow<ConnectionState> = _sharedState.asStateFlow()

        // ==================== 进程内单例（Activity 与 Service 共用） ====================
        // ⚠️ 之前 Activity 和 SignalingService 各自 new 一个客户端，同一 deviceId 注册两条
        // WebSocket：后端只保留后注册的那条，任一客户端 close() 又会把静态
        // _staticIsConnected 置 false，导致另一条明明连着却 send 失败
        // （表现为 TV 接听后 ACCEPT 发不出去、手机一直停在呼叫中）。
        private val sharedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        @Volatile
        private var sharedClient: SignalingClient? = null

        /** 取进程内共享的客户端；地址变化或已关闭时重建。 */
        @Synchronized
        fun getOrCreate(deviceId: String, url: String = FeatureFlags.SIGNALING_SERVER_URL): SignalingClient {
            val existing = sharedClient
            if (existing != null && !existing.closed && existing.url == url) return existing
            existing?.close()
            return SignalingClient(deviceId, url, sharedScope).also { sharedClient = it }
        }

        // 当前进程内活跃的客户端 — 供通话界面（CallScreen/CallActivity）发送 HANGUP
        @Volatile
        var active: SignalingClient? = null

        // 挂断事件：本端主动挂断或收到对端 HANGUP 都会触发，通话界面监听后关闭
        private val _hangupSignal = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        val hangupSignal: SharedFlow<Unit> = _hangupSignal.asSharedFlow()

        // For external checks (e.g. ReviveBroadcastReceiver queries this)
        @Volatile
        private var _staticIsConnected: Boolean = false
        fun isConnected(): Boolean = _staticIsConnected

        /**
         * Parse JSON string → SignalingMessage (or null if malformed).
         *
         * 用 Android SDK 自带 org.json.JSONObject — 支持嵌套 transport 对象（mediasoup 参数）。
         * 不再手写正则（正则只能 Map<String, String>，嵌套 JSON 会炸）。
         */
        fun fromJson(json: String): SignalingMessage? {
            return try {
                val root = org.json.JSONObject(json)
                val type = MessageType.valueOf(root.getString("type"))
                val from = root.getString("from")
                val to = if (root.isNull("to")) null else root.optString("to", null)
                val ts = root.optLong("timestamp", System.currentTimeMillis())

                // payload 可以是空对象 {}
                val payload = if (root.isNull("payload") || !root.has("payload")) {
                    emptyMap()
                } else {
                    jsonObjectToMap(root.getJSONObject("payload"))
                }

                SignalingMessage(type, from, to, payload, ts)
            } catch (e: Exception) {
                android.util.Log.w("JsonParser", "解析 JSON 失败: ${e.message} — raw=${json.take(100)}")
                null
            }
        }

        /** org.json.JSONObject → Map<String, Any>（递归，支持嵌套 JSONArray/JSONObject）。 */
        private fun jsonObjectToMap(obj: org.json.JSONObject): Map<String, Any> {
            val result = mutableMapOf<String, Any>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.get(k)
                result[k] = when (v) {
                    org.json.JSONObject.NULL -> ""
                    is org.json.JSONObject -> jsonObjectToMap(v)
                    is org.json.JSONArray -> jsonArrayToList(v)
                    is Number -> v
                    is Boolean -> v
                    is String -> v
                    else -> v.toString()
                }
            }
            return result
        }

        private fun jsonArrayToList(arr: org.json.JSONArray): List<Any> {
            val result = mutableListOf<Any>()
            for (i in 0 until arr.length()) {
                val v = arr.get(i)
                result.add(when (v) {
                    org.json.JSONObject.NULL -> ""
                    is org.json.JSONObject -> jsonObjectToMap(v)
                    is org.json.JSONArray -> jsonArrayToList(v)
                    is Number -> v
                    is Boolean -> v
                    is String -> v
                    else -> v.toString()
                })
            }
            return result
        }
    }

    // ==================== Public API ====================

    /** Start connection (call this once). Idempotent. */
    fun connect() {
        if (closed) {
            Log.w(tag, "connect() called after close() — ignored")
            return
        }
        if (_connectionState.value == ConnectionState.CONNECTING ||
            _connectionState.value == ConnectionState.CONNECTED) {
            Log.d(tag, "Already ${_connectionState.value} — skipping connect")
            return
        }
        setState(ConnectionState.CONNECTING)
        Log.i(tag, "Connecting to $url...")
        openWebSocket()
    }

    /** Graceful shutdown (permanent — don't reconnect). */
    fun close() {
        Log.i(tag, "close() — permanent shutdown")
        closed = true
        heartbeatJob?.cancel()
        reconnectJob?.cancel()
        webSocket?.close(1000, "Client closing")
        webSocket = null
        if (active === this) active = null
        setState(ConnectionState.DISCONNECTED)
        _staticIsConnected = false
    }

    /**
     * 本端主动挂断：发送 HANGUP 信令并广播挂断事件（本进程内所有界面据此退出通话）。
     */
    fun requestHangup(from: String, to: String) {
        send(SignalingMessage(MessageType.HANGUP, from, to))
        _hangupSignal.tryEmit(Unit)
    }

    /**
     * Send a message to the server (thread-safe — OkHttp WebSocket.sendMessage is). */
    fun send(msg: SignalingMessage) {
        val ws = webSocket
        // 用本实例自己的连接状态判断，避免被其它实例的 close()/onClosed 误置的
        // 静态标志 _staticIsConnected 干扰（多实例场景下会让 ACCEPT/HANGUP 发不出去）。
        if (ws == null || _connectionState.value != ConnectionState.CONNECTED) {
            Log.w(tag, "Cannot send ${msg.type} — not connected (state=${_connectionState.value})")
            return
        }
        val json = msg.toJson()
        Log.d(tag, "Sending: ${msg.toShortLog()}")
        ws.send(json)
    }

    /** Notify of network change → reset backoff, reconnect immediately. */
    fun onNetworkChanged() {
        if (closed) return
        Log.i(tag, "Network changed — reset backoff, immediate reconnect")
        reconnectAttempt = 0
        if (_connectionState.value == ConnectionState.CONNECTED ||
            _connectionState.value == ConnectionState.RECONNECTING) {
            webSocket?.close(1001, "Network changed")
        }
        setState(ConnectionState.NETWORK_LOSS)
        // Immediate reconnect in background
        scope.launch {
            delay(500)  // Let network stabilize a bit
            attemptReconnect()
        }
    }

    /** Revive helper: called by ReviveBroadcastReceiver → reconnect if disconnected. */
    fun ensureConnected() {
        if (!_staticIsConnected && !closed) {
            Log.i(tag, "ensureConnected() — reconnecting on external wake signal")
            reconnectAttempt = 0
            connect()
        }
    }

    // ==================== WebSocket Lifecycle ====================

    private fun openWebSocket() {
        val request = try {
            Request.Builder().url(url).build()
        } catch (e: IllegalArgumentException) {
            Log.e(tag, "信令地址无效，停止连接: $url", e)
            setState(ConnectionState.DISCONNECTED)
            return
        }
        webSocket = okHttpClient.newWebSocket(request, object : WebSocketListener() {

            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(tag, "WebSocket OPEN — sending REGISTER as '$deviceId'")
                reconnectAttempt = 0
                setState(ConnectionState.CONNECTED)
                _staticIsConnected = true

                // Send REGISTER with our local/public IPs (NetworkAddressScanner populates this later)
                val registerMsg = SignalingMessage(
                    type = MessageType.REGISTER,
                    from = deviceId,
                    to = null
                )
                webSocket.send(registerMsg.toJson())

                // Start heartbeat loop
                startHeartbeat()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = fromJson(text)
                if (msg != null) {
                    Log.d(tag, "RECV: ${msg.toShortLog()}")
                    _incomingMessages.tryEmit(msg)
                    if (msg.type == MessageType.HANGUP) {
                        _hangupSignal.tryEmit(Unit)
                    }
                } else {
                    Log.w(tag, "Failed to parse incoming message: ${text.take(200)}")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                // onFailure fires BEFORE onClosed — handle failure HERE, not in both
                val wasConnected = _staticIsConnected
                Log.w(tag, "WebSocket FAILURE connected=$wasConnected reason=${t.message}")
                _staticIsConnected = false
                heartbeatJob?.cancel()
                setState(if (FeatureFlags.AUTO_RECONNECT) {
                    ConnectionState.RECONNECTING
                } else {
                    ConnectionState.DISCONNECTED
                })
                if (FeatureFlags.AUTO_RECONNECT && !closed) {
                    scheduleReconnect()
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(tag, "WebSocket CLOSED code=$code reason=$reason")
                heartbeatJob?.cancel()
                _staticIsConnected = false
                // Only set DISCONNECTED if NOT already in RECONNECTING state (onFailure handles reconnect)
                if (_connectionState.value != ConnectionState.RECONNECTING) {
                    setState(ConnectionState.DISCONNECTED)
                }
            }
        })
    }

    // ==================== Heartbeat Loop ====================

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            Log.d(tag, "Heartbeat loop started — interval=${FeatureFlags.HEARTBEAT_INTERVAL_MS}ms")
            while (isActive) {
                delay(FeatureFlags.HEARTBEAT_INTERVAL_MS)
                if (!_staticIsConnected || !isActive) break
                val hb = SignalingMessage(MessageType.HEARTBEAT, deviceId, null)
                val ws = webSocket
                if (ws != null) {
                    val sent = ws.send(hb.toJson())
                    if (sent) {
                        Log.d(tag, "[HEARTBEAT] sent ts=${hb.timestamp}")
                    } else {
                        Log.w(tag, "[HEARTBEAT] send() returned false — connection likely closed")
                    }
                }
            }
            Log.d(tag, "Heartbeat loop ended")
        }
    }

    // ==================== Reconnect with Exponential Backoff ====================

    private fun scheduleReconnect() {
        reconnectAttempt++
        val delayMs = calculateBackoffDelay(reconnectAttempt)
        Log.i(tag, "[RECONNECT] attempt=$reconnectAttempt delay=${delayMs}ms (backoff)")

        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(delayMs)
            attemptReconnect()
        }
    }

    private fun attemptReconnect() {
        if (closed) return
        if (_connectionState.value == ConnectionState.CONNECTED) return
        setState(ConnectionState.CONNECTING)
        Log.i(tag, "[RECONNECT] Actually trying...")
        openWebSocket()
    }

    /** Calculates exponential backoff: 1s → 2s → 4s → 8s → 16s → capped at 30s */
    private fun calculateBackoffDelay(attempt: Int): Long {
        val base = 1000L * (1 shl (attempt.coerceAtMost(5) - 1))  // 1000 * 2^(n-1)
        return base.coerceAtMost(30_000L)
    }

    // ==================== JSON (lightweight — no kotlinx-serialization dep) ====================
    // 序列化用 Android 自带 org.json.JSONObject — 自动处理嵌套 Map/List。

    private fun SignalingMessage.toJson(): String {
        val root = org.json.JSONObject()
        root.put("type", type.name)
        root.put("from", from)
        root.put("to", to as Any?)
        // payload: Map<String, Any> → 自动处理嵌套（JSONObject.put 会递归 toString 或转 JSON）
        val payloadObj = org.json.JSONObject()
        payload.forEach { (k, v) ->
            try { payloadObj.put(k, v as Any) } catch (_: Exception) { payloadObj.put(k, v.toString()) }
        }
        root.put("payload", payloadObj)
        root.put("timestamp", timestamp)
        return root.toString()
    }
}
