package com.homebell.core.config

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * ================================================================
 * AppSettings — 用户可配置项的持久化 + 响应式状态流。
 *
 * ❌ FeatureFlags 是 build-time 常量 — 硬编码在代码里无法在 App 内改。
 * ✅ AppSettings 是 runtime 设置 — 用户在 SettingsActivity 里改了立即生效，
 *    SharedPreferences 保证重启后保留。
 *
 * 默认值 = FeatureFlags 里的值（兼容 build-time 常量的初始语义）。
 *
 * 观察模式：
 *   scope.launch { AppSettings.observeSignalingUrl(context).collect { url ->
 *       signalingClient.disconnect(); signalingClient = SignalingClient(url, ...)
 *   }}
 *
 * ================================================================
 */
object AppSettings {

    const val PREFS_NAME = "homebell_settings"

    // ==================== 偏好键（和 FeatureFlags 默认值对齐） ====================
    const val KEY_SIGNALING_URL = "signaling_url"
    const val KEY_COTURN_ENDPOINT = "coturn_endpoint_url"
    const val KEY_MEDIA_BRIDGE_ENABLED = "media_bridge_enabled"
    const val KEY_MEDIA_BRIDGE_MODE = "media_bridge_mode"
    const val KEY_PIP_ENABLED = "pip_enabled"
    const val KEY_LAN_PREFERRED_ICE = "lan_preferred_ice"
    const val KEY_DEVICE_ID_OVERRIDE = "device_id_override"   // 空 = 用 BuildConfig 里的默认
    const val KEY_CAMERA_ENABLED = "camera_enabled"           // false = 不用摄像头（只语音）
    const val KEY_API_TOKEN = "api_token"                     // 后端接口鉴权 Token（密码）
    const val KEY_KEEP_ALIVE_ENABLED = "keep_alive_enabled"   // 手机端后台保活（常驻前台服务）

    // ==================== StateFlow（UI 观察） ====================
    // 每个设置项独立 StateFlow — 哪个变了 UI 只更新对应区域
    private val _signalingUrl = MutableStateFlow<String?>(null)
    val signalingUrl: StateFlow<String?> = _signalingUrl.asStateFlow()

    private val _mediaBridgeEnabled = MutableStateFlow<Boolean?>(null)
    val mediaBridgeEnabled: StateFlow<Boolean?> = _mediaBridgeEnabled.asStateFlow()

    private val _connectionTestResult = MutableStateFlow<ConnectionTestResult?>(null)
    val connectionTestResult: StateFlow<ConnectionTestResult?> = _connectionTestResult.asStateFlow()

    // ==================== 初始化（App 启动时调用一次） ====================
    fun init(context: Context) {
        val p = prefs(context)
        _signalingUrl.value = p.getString(KEY_SIGNALING_URL, FeatureFlags.SIGNALING_SERVER_URL)
        _mediaBridgeEnabled.value = p.getBoolean(KEY_MEDIA_BRIDGE_ENABLED, FeatureFlags.MEDIA_BRIDGE_ENABLED)
    }

    fun prefs(context: Context): SharedPreferences {
        return context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    // ==================== Signaling URL ====================
    /** 去掉用户在电视/手机键盘输入时混入的空白字符（如 "192.0.2 .10"）。 */
    private fun normalizeUrl(raw: String?): String =
        (raw ?: "").filterNot { it.isWhitespace() }.ifBlank { FeatureFlags.SIGNALING_SERVER_URL }

    fun getSignalingUrl(context: Context): String {
        return normalizeUrl(prefs(context).getString(KEY_SIGNALING_URL, FeatureFlags.SIGNALING_SERVER_URL))
    }

    fun setSignalingUrl(context: Context, url: String) {
        val normalized = normalizeUrl(url)
        prefs(context).edit().putString(KEY_SIGNALING_URL, normalized).apply()
        _signalingUrl.value = normalized
    }

    // ==================== Media Bridge (SFU) ====================
    fun isMediaBridgeEnabled(context: Context): Boolean {
        return prefs(context).getBoolean(KEY_MEDIA_BRIDGE_ENABLED, FeatureFlags.MEDIA_BRIDGE_ENABLED)
    }

    fun setMediaBridgeEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_MEDIA_BRIDGE_ENABLED, enabled).apply()
        _mediaBridgeEnabled.value = enabled
    }

    // ==================== 摄像头允许（用户禁用则 App 不请求摄像头权限） ====================
    fun isCameraAllowed(context: Context): Boolean {
        return prefs(context).getBoolean(KEY_CAMERA_ENABLED, true)
    }

    fun setCameraAllowed(context: Context, allowed: Boolean) {
        prefs(context).edit().putBoolean(KEY_CAMERA_ENABLED, allowed).apply()
    }

    // ==================== 接口鉴权 Token（密码） ====================
    fun getApiToken(context: Context): String {
        return prefs(context).getString(KEY_API_TOKEN, FeatureFlags.API_TOKEN)
            ?.trim().orEmpty().ifBlank { FeatureFlags.API_TOKEN }
    }

    fun setApiToken(context: Context, token: String) {
        prefs(context).edit().putString(KEY_API_TOKEN, token.trim()).apply()
    }

    // ==================== 后台保活（手机端） ====================
    fun isKeepAliveEnabled(context: Context): Boolean {
        return prefs(context).getBoolean(KEY_KEEP_ALIVE_ENABLED, true)
    }

    fun setKeepAliveEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_KEEP_ALIVE_ENABLED, enabled).apply()
    }

    // ==================== Coturn endpoint URL ====================
    fun getCoturnEndpoint(context: Context): String {
        return prefs(context).getString(KEY_COTURN_ENDPOINT, FeatureFlags.COTURN_ENDPOINT_URL)
            ?: FeatureFlags.COTURN_ENDPOINT_URL
    }

    fun setCoturnEndpoint(context: Context, url: String) {
        prefs(context).edit().putString(KEY_COTURN_ENDPOINT, url).apply()
    }

    // ==================== Test connection（设置页点"测试连接"按钮） ====================
    /** 异步测试 WebSocket 握手 — 真正发起 ws 握手，收到 101 Upgrade 才算成功。 */
    fun testSignalingConnection(context: Context, url: String) {
        val safeUrl = normalizeUrl(url)
        _connectionTestResult.value = ConnectionTestResult.Testing(safeUrl)
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.SupervisorJob())
        scope.launch {
            val client = okhttp3.OkHttpClient.Builder()
                .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                .build()
            val latch = java.util.concurrent.CountDownLatch(1)
            var result: ConnectionTestResult? = null
            val ws = try {
                client.newWebSocket(
                    okhttp3.Request.Builder().url(safeUrl).build(),
                    object : okhttp3.WebSocketListener() {
                        override fun onOpen(webSocket: okhttp3.WebSocket, response: okhttp3.Response) {
                            val latencyMs =
                                (response.receivedResponseAtMillis - response.sentRequestAtMillis).coerceAtLeast(0)
                            result = ConnectionTestResult.Success(safeUrl, latencyMs)
                            webSocket.close(1000, "test done")
                            latch.countDown()
                        }

                        override fun onFailure(
                            webSocket: okhttp3.WebSocket,
                            t: Throwable,
                            response: okhttp3.Response?
                        ) {
                            result = ConnectionTestResult.Fail(
                                safeUrl,
                                response?.let { "HTTP ${it.code}" } ?: (t.message ?: "连接失败")
                            )
                            latch.countDown()
                        }
                    }
                )
            } catch (e: Exception) {
                _connectionTestResult.value = ConnectionTestResult.Fail(safeUrl, "地址无效：${e.message}")
                return@launch
            }
            latch.await(6, java.util.concurrent.TimeUnit.SECONDS)
            ws.cancel()
            _connectionTestResult.value = result ?: ConnectionTestResult.Fail(safeUrl, "连接超时")
        }
    }

    // ==================== 预设服务器地址（下拉快速选择） ====================
    // 占位地址（RFC 5737 示例段）—— 部署时替换为你自己的环境地址。
    // 生产环境建议启用 TLS：wss://<域名>/ws
    // 测试 / 开发环境：ws://<局域网IP>:8080/ws
    val LAN_PRESETS: List<String> = listOf(
        "wss://your-domain.example/ws",
        "ws://192.0.2.10:8080/ws",
        "ws://192.0.2.11:8080/ws"
    )

    // ==================== 测试结果数据类 ====================
    sealed class ConnectionTestResult {
        data class Testing(val url: String) : ConnectionTestResult()
        data class Success(val url: String, val latencyMs: Long) : ConnectionTestResult()
        data class Fail(val url: String, val reason: String) : ConnectionTestResult()
    }
}
