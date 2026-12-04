package com.homebell.signaling;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketSession;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * ================================================================
 * SessionRegistry — deviceId ↔ WebSocketSession 双向映射。
 *
 * 职责（单一，没有任何业务逻辑）：
 *   1. SignalingWebSocketHandler 在 REGISTER / afterConnectionClosed 时
 *      调用 register() / unregister()。
 *   2. MessageRouter / MediaBridgeService 在转发消息时调用 getSession()。
 *
 * ⚠️ 为什么存在 — 解耦循环依赖：
 *   之前 SignalingWebSocketHandler 自己维护 sessionMap，
 *   MessageRouter 又注入 SignalingWebSocketHandler 来 getSession()，
 *   而 SignalingWebSocketHandler 注入 MessageRouter 来 route()，
 *   形成 ↔ 循环。
 *
 *   SessionRegistry 是"依赖下沉"：双方都依赖它，它不依赖任何业务 Bean。
 *   最终 DAG：
 *     SignalingWebSocketHandler → MessageRouter + SessionRegistry
 *     MessageRouter             → SessionRegistry + DeviceRegistry + ObjectMapper
 *     MediaBridgeService        → SessionRegistry + SignalingMessage router
 * ================================================================
 *
 * 线程安全：ConcurrentHashMap。WebSocketSession.sendMessage() 仍需调用方
 * 在 Session 对象上 synchronized（见 MessageRouter.forward()）。
 */
@Component
public class SessionRegistry {

    private static final Logger log = LoggerFactory.getLogger(SessionRegistry.class);

    /** deviceId ("phone" | "tv" | future SFU worker) → WebSocketSession */
    private final ConcurrentMap<String, WebSocketSession> sessionMap = new ConcurrentHashMap<>();

    // ==================== 注册 / 解绑 ====================

    /**
     * Bind deviceId ↔ session。
     * 如果同一 deviceId 已存在旧 session（设备重连），关闭旧 session 后替换。
     *
     * @return 被替换掉的旧 session（或 null）—— 调用方决定如何处理
     */
    public WebSocketSession register(String deviceId, WebSocketSession session) {
        WebSocketSession old = sessionMap.put(deviceId, session);
        if (old != null && old.isOpen() && old != session) {
            log.info("[SESSION] Device '{}' re-registered — replacing old session", deviceId);
            try {
                old.close(org.springframework.web.socket.CloseStatus.SERVER_ERROR);
            } catch (Exception ignored) { /* 关不掉就不管 */ }
        }
        log.info("[SESSION] Registered '{}'", deviceId);
        return old;
    }

    /**
     * Unbind session 对应的 deviceId。
     * WebSocket close 回调时调用 —— 匹配引用才删，避免误伤新 session。
     */
    public void unbind(WebSocketSession session) {
        sessionMap.entrySet().removeIf(entry -> entry.getValue() == session);
    }

    /** 显式移除（设备下线、手动清理）。 */
    public void remove(String deviceId) {
        sessionMap.remove(deviceId);
        log.info("[SESSION] Removed '{}'", deviceId);
    }

    // ==================== 查询 ====================

    /** 返回 deviceId 绑定的 session（可能 null）。 */
    public WebSocketSession getSession(String deviceId) {
        return sessionMap.get(deviceId);
    }

    /** 返回在线 deviceId 快照。 */
    public Set<String> allDeviceIds() {
        return sessionMap.keySet();
    }

    /** deviceId 是否已连接（session 存在且 isOpen）。 */
    public boolean isOnline(String deviceId) {
        WebSocketSession s = sessionMap.get(deviceId);
        return s != null && s.isOpen();
    }

    /** 当前在线设备数。 */
    public int size() {
        return sessionMap.size();
    }
}
