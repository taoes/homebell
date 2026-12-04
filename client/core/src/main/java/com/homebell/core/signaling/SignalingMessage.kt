package com.homebell.core.signaling

// Signaling message type — MUST match backend's MessageType enum exactly
enum class MessageType {
    // ── 阶段 1：信令（原有 10 种） ──
    REGISTER,
    HEARTBEAT,
    CALL,
    RING,
    ACCEPT,
    REJECT,
    SDP_OFFER,
    SDP_ANSWER,
    ICE_CANDIDATE,
    HANGUP,

    // ── 阶段 2：SFU 媒体协商（4 种，新增 — 方案 1 下行转码） ──
    MEDIA_TRANSPORT_CONFIG,   // Server → Client: mediasoup ProducerTransport/ConsumerTransport 参数
    MEDIA_PRODUCER_READY,     // Client → Server: ProducerTransport.connect() 完成
    MEDIA_CONSUMER_READY,     // Client → Server: ConsumerTransport.connect() 完成
    MEDIA_BRIDGE_ERROR        // Server → Client: mediasoup sidecar 不可用 → 降级 P2P
}

/**
 * Signaling message — identical JSON schema on client and server.
 *
 * payload 类型改为 Map<String, Any> — 兼容原有 Map<String, String>，
 * 同时支持 SFU MEDIA_TRANSPORT_CONFIG 里的嵌套 transport 对象（mediasoup 参数）。
 *
 * 解析：SignalingClient.JsonParser 用 Android 自带 org.json.JSONObject。
 */
data class SignalingMessage(
    val type: MessageType,
    val from: String,                       // "phone" | "tv"
    val to: String?,                        // target deviceId (null for REGISTER/HEARTBEAT)
    val payload: Map<String, Any> = emptyMap(),
    val timestamp: Long = System.currentTimeMillis()
) {
    fun toShortLog(): String =
        "[SIG] type=$type from=$from to=$to payloadKeys=${payload.keys} ts=$timestamp"

    // Fluent builders for cleaner call sites
    fun put(key: String, value: Any) = copy(payload = payload + (key to value))

    companion object {
        fun call(from: String) = SignalingMessage(MessageType.CALL, from, "tv")
        fun ring(from: String, to: String) = SignalingMessage(MessageType.RING, from, to)
        fun accept(from: String, to: String) = SignalingMessage(MessageType.ACCEPT, from, to)
        fun reject(from: String, to: String) = SignalingMessage(MessageType.REJECT, from, to)
        fun hangup(from: String, to: String) = SignalingMessage(MessageType.HANGUP, from, to)
    }
}
