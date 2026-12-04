package com.homebell.signaling;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homebell.device.DeviceRegistry;
import com.homebell.sfu.MediaBridgeService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.util.Map;

/**
 * 纯消息路由 —— "找到目标 session 转发" + SFU 初始化/释放分支。
 *
 * 路由规则（按 SFU / P2P 分开）：
 *   ── CALL (phone → server) ──
 *     SFU mode:  转发 RING → tv，不创建 offer（MediaBridgeService 接手）
 *     P2P mode:  转发 RING → tv，后续 phone 发 SDP_OFFER
 *
 *   ── ACCEPT (tv → server) ──
 *     SFU mode:  MediaBridgeService.initCallAfterAccept() → 创建 transport
 *                → 下发 MEDIA_TRANSPORT_CONFIG 给两端
 *     P2P mode:  直转发给 phone → phone 发 SDP_OFFER → tv 发 SDP_ANSWER
 *
 *   ── REJECT (tv → server) ── 直转发给 phone
 *   ── SDP_OFFER/ANSWER ── P2P 模式下直转发；SFU 模式忽略
 *   ── ICE_CANDIDATE ── P2P 模式下直转发；SFU 模式忽略（mediasoup 内部处理）
 *   ── HANGUP ── 直转发 + SFU 模式下释放 call
 *
 * ⚠️ MediaBridgeService 可能因为 mediasoup 不可用而返回 null → 自动降级 P2P
 *
 * 依赖 DAG（单向，循环依赖已消除）：
 *   MessageRouter → SessionRegistry + DeviceRegistry + MediaBridgeService + ObjectMapper
 *   MediaBridgeService → MessageRouter.forwardRaw() ← 用的是同一个 MessageRouter Bean，
 *     但 MediaBridgeService 只调 forwardRaw()，不反向依赖 SessionRegistry，所以没循环。
 */
@Component
public class MessageRouter {

    private static final Logger log = LoggerFactory.getLogger(MessageRouter.class);

    private final ObjectMapper objectMapper;
    private final SessionRegistry sessionRegistry;
    private final DeviceRegistry deviceRegistry;
    private final MediaBridgeService mediaBridge;

    public MessageRouter(ObjectMapper objectMapper,
                         SessionRegistry sessionRegistry,
                         DeviceRegistry deviceRegistry,
                         MediaBridgeService mediaBridge) {
        this.objectMapper = objectMapper;
        this.sessionRegistry = sessionRegistry;
        this.deviceRegistry = deviceRegistry;
        this.mediaBridge = mediaBridge;
    }

    // ==================== SignalingWebSocketHandler 调用的入口 ====================

    /** REGISTER 后 — 更新 SessionRegistry + Redis。 */
    public void onDeviceRegistered(String deviceId, WebSocketSession session) {
        deviceRegistry.register(deviceId, session);
    }

    /** HEARTBEAT — 刷新 Redis TTL。 */
    public void onHeartbeat(String deviceId) {
        if (deviceId != null) {
            deviceRegistry.renewHeartbeat(deviceId);
        }
    }

    /** 路由业务消息。 */
    public void route(SignalingMessage msg) {
        String from = msg.getFrom();
        String to = msg.getTo();

        if (from == null || to == null || from.equals(to)) {
            log.warn("[ROUTE] 非法消息（from/to 为空或相同）: {}", msg.toShortLog());
            return;
        }

        switch (msg.getType()) {
            case CALL:
                // phone → server：改类型为 RING → 转发给 tv
                SignalingMessage ring = SignalingMessage.of(MessageType.RING, from, to);
                forward(ring);
                break;

            case ACCEPT:
                // tv → server：触发 SFU 初始化
                String callId = mediaBridge.initCallAfterAccept(from, to);
                if (callId != null) {
                    // SFU 模式 — 后续传输参数由 MediaBridgeService 下发
                    log.info("[ROUTE] ACCEPT → SFU mode callId={}", callId);
                    // 同时把 ACCEPT 转发给 phone — 通知它可以准备 ProducerTransport
                    forward(msg);
                } else {
                    // P2P 模式 — 传统 SDP 流程
                    log.info("[ROUTE] ACCEPT → P2P mode (mediasoup 不可用或禁用)");
                    forward(msg);
                }
                break;

            case REJECT:
                forward(msg);
                break;

            case SDP_OFFER:
            case SDP_ANSWER:
            case ICE_CANDIDATE:
                // P2P 模式消息。SFU 模式下忽略（mediasoup 内部处理 ICE）。
                if (mediaBridge.isCallActiveBetween(from, to)) {
                    log.debug("[ROUTE] SDP/ICE 消息在 SFU 模式下忽略 callId={}",
                            mediaBridge.findByDevice(from) != null ? mediaBridge.findByDevice(from).callId : "?");
                } else {
                    forward(msg);
                }
                break;

            case HANGUP:
                // 直转发 + 释放 SFU 资源
                forward(msg);
                MediaBridgeService.CallSession sess = mediaBridge.findByDevice(from);
                if (sess != null) {
                    mediaBridge.hangup(sess.callId);
                }
                break;

            default:
                // MEDIA_TRANSPORT_CONFIG / MEDIA_PRODUCER_READY 等 SFU 内部消息 — 不做路由
                log.debug("[ROUTE] SFU 内部消息 type={} from={} — 已在 MediaBridgeService 处理", msg.getType(), from);
        }
    }

    // ==================== MediaBridgeService 直接调用 ====================

    /**
     * 绕过 route 分支直接转发 —— MediaBridgeService 下发 MEDIA_TRANSPORT_CONFIG 时用。
     *
     * 为什么需要：route() 里 default 分支不处理 SFU 内部消息，
     * 但 MediaBridgeService 需要给 phone 和 tv 发 MEDIA_TRANSPORT_CONFIG。
     */
    public void forwardRaw(SignalingMessage msg) {
        forward(msg);
    }

    // ==================== 转发实现 ====================

    /**
     * 发送消息给目标设备。
     *
     * ⚠️ 线程安全：WebSocketSession.sendMessage() 不是线程安全的。
     * 这里在 session 对象上 synchronized —— 串行化到同一 session 的所有发送。
     * SessionRegistry 负责并发查找。
     */
    private void forward(SignalingMessage msg) {
        String targetDeviceId = msg.getTo();
        WebSocketSession targetSession = sessionRegistry.getSession(targetDeviceId);

        if (targetSession == null || !targetSession.isOpen()) {
            log.warn("[ROUTE] 目标 '{}' 不在线 — 无法转发 type={}.",
                    targetDeviceId, msg.getType());
            return;
        }

        try {
            String json = objectMapper.writeValueAsString(msg);
            synchronized (targetSession) {
                targetSession.sendMessage(new TextMessage(json));
            }
            log.debug("[ROUTE] 转发 OK: {} → {} type={}", msg.getFrom(), targetDeviceId, msg.getType());
        } catch (Exception e) {
            log.warn("[ROUTE] 发给 '{}' 失败: {}", targetDeviceId, e.getMessage());
        }
    }
}
