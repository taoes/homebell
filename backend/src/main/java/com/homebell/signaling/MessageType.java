package com.homebell.signaling;

/**
 * ================================================================
 * Signaling Message Types — 扩展至 14 种（SFU 半中继模式）
 *
 * ── PHASE 1：信令（CALL/RING/ACCEPT/REJECT/HANGUP — 不变）────────
 * ── PHASE 2：媒体协商（SFU ProducerTransport/ConsumerTransport）─────
 * ── PHASE 3：WebRTC PeerConnection — mediasoup 内部处理（不经 SpringBoot）─
 *
 * SFU 半中继模式消息流（方案 1，下行转码）：
 *
 *   [Phone]                         [Server]                      [TV]
 *      │                               │                            │
 *      │──CALL────────────────────────►Server──RING──────────────►│
 *      │◄──ACCEPT─────────────────────Server◄──ACCEPT────────────│
 *      │                               │                            │
 *      │──MEDIA_TRANSPORT_CONFIG_REQ──►Server                       │
 *      │                               │  ┌─POST /sfu/phone/transport  ─┐
 *      │                               │  └─mediasoup sidecar 生成参数 ─┘
 *      │◄──MEDIA_TRANSPORT_CONFIG─────Server                       │
 *      │                               │                            │
 *      │──MEDIA_PRODUCER_READY────────►Server                       │
 *      │                               │  ┌─POST /sfu/phone/producer    ─┐
 *      │                               │  └─mediasoup 创建 Producer       ─┘
 *      │                               │                            │
 *      │                               │  ┌─POST /sfu/tv/transport       ─┐
 *      │                               │  └─mediasoup 生成 Consumer 参数 ─┘
 *      │                               │──MEDIA_TRANSPORT_CONFIG────►│
 *      │                               │                            │
 *      │                               │  ┌─POST /sfu/tv/consumer        ─┐
 *      │                               │  └─mediasoup 创建 Consumer       ─┘
 *      │                               │◄──MEDIA_CONSUMER_READY────────│
 *      │                               │                            │
 *      │  ════════ ffmpeg 下行转码（mediasoup-worker 内部） ════════   │
 *      │  低码率  ────── ConsumerTransport ──────────────► TV 解码    │
 *      │                               │                            │
 *      │──HANGUP──────────────────────►Server──HANGUP─────────────►│
 *
 * ⚠️ mediasoup 的内部 WebSocket 消息（connect/produce/consume）
 *    直接走 mediasoup 自己的 ws://server:3000，不经过 SpringBoot 的 /ws。
 *    SpringBoot 只负责「告诉客户端 mediasoup 地址 + Producer/Consumer 参数」。
 *
 * ================================================================
 */
public enum MessageType {

    // ── 阶段 1：信令（10 种，原有） ──
    REGISTER,
    HEARTBEAT,
    CALL,
    RING,
    ACCEPT,
    REJECT,
    SDP_OFFER,        // ← 保留 P2P 兼容，SFU 模式下不再用
    SDP_ANSWER,       // ← 保留 P2P 兼容，SFU 模式下不再用
    ICE_CANDIDATE,    // ← 保留 P2P 兼容，SFU 模式下不再用
    HANGUP,

    // ── 阶段 2：SFU 媒体协商（4 种，新增） ──
    MEDIA_TRANSPORT_CONFIG,   // Server → Client: mediasoup transport 参数（WebRtcTransport 信息）
    MEDIA_PRODUCER_READY,     // Client → Server: ProducerTransport.connect() 完成
    MEDIA_CONSUMER_READY,     // Client → Server: ConsumerTransport.connect() 完成
    MEDIA_BRIDGE_ERROR        // Server → Client: mediasoup sidecar 不可用 / 初始化失败
}
