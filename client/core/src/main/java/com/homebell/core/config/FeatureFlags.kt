package com.homebell.core.config

/**
 * =======================================================
 * FeatureFlags — all tunable client-side config lives here.
 *
 * Production override strategy:
 *   1. Change constants directly → rebuild APK (simplest, default)
 *   2. Future: move to SharedPreferences for runtime config (TODO)
 *
 * DOMAIN CONFIG:
 *   默认值为占位地址（RFC 5737 文档示例段），部署前请替换成你自己的服务器。
 *   也可在 App 设置页运行期修改（写入 SharedPreferences）。
 *   SIGNALING_SERVER_URL 示例:
 *     - wss://your-domain.example/ws   (生产环境 — 启用 TLS)
 *     - ws://192.0.2.10:8080/ws        (局域网 / 测试环境)
 *
 * =======================================================
 */
object FeatureFlags {

    // ==================== Signaling Server URL (★ user-configurable) ====================
    // 占位默认值 —— 部署时请在 App 设置页填写实际地址（或构建前改这里）
    const val SIGNALING_SERVER_URL = "ws://192.0.2.10:8080/ws"

    // Coturn + SFU 端点（客户端启动后可从 /api/coturn 拉，先硬编码兜底）
    // 占位默认值 —— 与信令地址保持同源
    const val COTURN_ENDPOINT_URL = "http://192.0.2.10:8080/api/coturn"

    // Device identity — hardcoded for this 2-person system
    const val DEVICE_ID_PHONE = "phone"
    const val DEVICE_ID_TV = "tv"

    /** 后端接口鉴权 Token（与 homebell.security.api-token 保持一致）；留空 = 未配置，请在 App 设置页填写 */
    const val API_TOKEN = ""

    // ==================== SFU Media Bridge (方案 1 下行转码) ====================
    // true = 优先尝试 SFU；mediasoup sidecar 不可用时自动降级 P2P（后端 initCallAfterAccept 返回 null）
    // false = 完全走传统 Mesh P2P（直连 coturn + ICE）
    const val MEDIA_BRIDGE_ENABLED = true
    // "sfu-half" (方案1) | "sfu-full" (方案2) | "p2p" (传统直连)
    const val MEDIA_BRIDGE_MODE = "sfu-half"

    // ==================== Coturn STUN/TURN (ICE fallback) ====================
    // 默认值 —— 客户端启动后从 /api/coturn 拉真实值覆盖
    val STUN_URLS = listOf(
        "stun:stun.l.google.com:19302",
        "stun:stun.miwifi.com:3478",
        "stun:coturn.local:3478"   // Local coturn (if Docker Compose running on LAN)
    )
    val TURN_URLS = listOf(
        "turn:coturn.local:3478?transport=udp"
    )
    const val TURN_USERNAME = "homebell"
    // 部署时由你自行设置，勿提交真实凭据
    const val TURN_PASSWORD = ""

    // ==================== Signaling Client Behavior ====================
    const val HEARTBEAT_INTERVAL_MS = 20_000L           // 20s — matches backend device.heartbeatIntervalSeconds
    const val AUTO_RECONNECT = true                     // Auto-reconnect on disconnect
    const val INITIAL_DEVICE_REGISTER = true            // Send REGISTER message on connect

    // ==================== TV-specific Feature Toggles ====================
    const val PIP_ENABLED = true
    const val OVERLAY_ENABLED = false
    const val FOREGROUND_SERVICE_ON_IDLE = false

    // ==================== ICE Candidate Sorting ====================
    const val LAN_PREFERRED = true       // Prioritize LAN IPv4 addresses in ICE list
}
