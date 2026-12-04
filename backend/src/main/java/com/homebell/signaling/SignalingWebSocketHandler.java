package com.homebell.signaling;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

/**
 * WebSocket 入口 —— 只负责解析 JSON + 转发给 MessageRouter。
 *
 * ==== 单一职责 ====
 *   1. 解析 JSON → SignalingMessage
 *   2. REGISTER 时绑定 deviceId ↔ session（调用 SessionRegistry）
 *   3. HEARTBEAT / 业务消息 → 交给 MessageRouter 路由
 *   4. close 回调 → 调用 SessionRegistry.unbind()
 *
 * ==== 线程安全 ====
 *   SessionRegistry 用 ConcurrentHashMap；
 *   转发到目标 session 时 MessageRouter 会 synchronized 在 session 上；
 *   Handler 本身无共享可变状态（sessionMap 已抽到 SessionRegistry）。
 *
 * ==== 依赖 DAG（单向，无循环） ====
 *   WebSocketConfig → SignalingWebSocketHandler
 *   SignalingWebSocketHandler → MessageRouter + SessionRegistry
 *   MessageRouter             → SessionRegistry + DeviceRegistry + ObjectMapper
 */
@Component
public class SignalingWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(SignalingWebSocketHandler.class);

    private final ObjectMapper objectMapper;
    private final MessageRouter messageRouter;
    private final SessionRegistry sessionRegistry;

    public SignalingWebSocketHandler(ObjectMapper objectMapper,
                                     MessageRouter messageRouter,
                                     SessionRegistry sessionRegistry) {
        this.objectMapper = objectMapper;
        this.messageRouter = messageRouter;
        this.sessionRegistry = sessionRegistry;
    }

    // ==================== WebSocket 回调 ====================

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        log.info("[WS] 连接建立 sessionId={}", session.getId());
        // session 还没绑定 deviceId —— 等客户端发 REGISTER
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        String payload = message.getPayload();
        SignalingMessage msg;
        try {
            msg = objectMapper.readValue(payload, SignalingMessage.class);
        } catch (Exception e) {
            log.warn("[WS] JSON 解析失败 session={}: {} — raw={}",
                    session.getId(), e.getMessage(), truncate(payload, 200));
            return;
        }

        log.debug("[WS] {} sessionId={}", msg.toShortLog(), session.getId());

        // ===== REGISTER: 绑定 deviceId → session =====
        if (msg.getType() == MessageType.REGISTER) {
            String deviceId = msg.getFrom();
            if (deviceId == null || deviceId.isBlank()) {
                log.warn("[WS] REGISTER 无 deviceId，丢弃。session={}", session.getId());
                return;
            }
            // SessionRegistry 处理重复注册（替换旧 session）
            sessionRegistry.register(deviceId, session);
            // 同时让 MessageRouter 通知 DeviceRegistry + MediaBridgeService
            messageRouter.onDeviceRegistered(deviceId, session);
            log.info("[WS] 设备 '{}' REGISTERED. localIp={} publicIp={}",
                    deviceId,
                    msg.getPayload().get("localIp"),
                    msg.getPayload().get("publicIp"));
            return;
        }

        // ===== HEARTBEAT: 刷新 Redis TTL =====
        if (msg.getType() == MessageType.HEARTBEAT) {
            String deviceId = msg.getFrom();
            messageRouter.onHeartbeat(deviceId);
            return;
        }

        // ===== 业务消息: 设备必须已注册 =====
        if (msg.getFrom() != null && !sessionRegistry.isOnline(msg.getFrom())) {
            log.warn("[WS] 设备 '{}' 未注册 — 丢弃 type={}", msg.getFrom(), msg.getType());
            return;
        }

        messageRouter.route(msg);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        // SessionRegistry.unbind 用引用匹配，只解绑这一个 session
        sessionRegistry.unbind(session);
        log.info("[WS] 连接关闭 sessionId={} reason={} online={}",
                session.getId(), status, sessionRegistry.allDeviceIds());
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        log.warn("[WS] 传输错误 sessionId={}: {}", session.getId(), exception.getMessage());
    }

    // ==================== 内部辅助 ====================

    private static String truncate(String s, int max) {
        if (s == null) return "null";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
