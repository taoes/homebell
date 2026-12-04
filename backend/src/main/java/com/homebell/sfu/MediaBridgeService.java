package com.homebell.sfu;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homebell.config.HomeBellProperties;
import com.homebell.signaling.MessageType;
import com.homebell.signaling.SessionRegistry;
import com.homebell.signaling.SignalingMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * MediaBridgeService — SpringBoot ↔ mediasoup sidecar 桥。
 *
 * ⚠️ 循环依赖修复（关键！）
 *   旧实现：MediaBridgeService → MessageRouter.forwardRaw()
 *           MessageRouter → MediaBridgeService（SFU 初始化 + hangup）
 *           → 循环！
 *
 *   新实现：MediaBridgeService → SessionRegistry.getSession() + 自己实现 send
 *           MessageRouter → MediaBridgeService（单向）
 *           → DAG，无循环。
 *
 * ── 职责 ──
 *   1. 收到 ACCEPT 后，初始化 mediasoup ProducerTransport（phone）+ ConsumerTransport（tv）
 *   2. 把 transport 参数通过 MEDIA_TRANSPORT_CONFIG 信令下发给两端
 *   3. 收到 HANGUP 后，释放 mediasoup 里的 call 资源
 *
 * ── HTTP 协议（和 mediasoup sidecar 约定） ──
 *   POST /sfu/call/init              → { callId, routerId }
 *   POST /sfu/call/{callId}/producer-transport  → ProducerTransport 参数（给 phone）
 *   POST /sfu/call/{callId}/consumer-transport  → ConsumerTransport 参数（给 tv）+ ffmpeg pipe
 *   POST /sfu/call/{callId}/hangup              → 释放所有
 *
 * ── 降级行为 ──
 *   mediasoup 没起 / 超时 → 打 warn 日志 → initCallAfterAccept() 返回 null
 *   → MessageRouter.ACCEPT 分支自动走 P2P 路径。
 *
 * ── 线程安全 ──
 *   activeCalls 用 ConcurrentHashMap。
 *   send() 方法在 WebSocketSession 上 synchronized（MessageRouter.forward() 相同策略）。
 */
@Service
public class MediaBridgeService {

    private static final Logger log = LoggerFactory.getLogger(MediaBridgeService.class);

    private final HomeBellProperties props;
    private final ObjectMapper mapper;
    private final SessionRegistry sessionRegistry;  // ← 替代 MessageRouter 依赖！

    /** 当前活跃通话 callId → CallSession（transport 参数缓存）。 */
    private final ConcurrentMap<String, CallSession> activeCalls = new ConcurrentHashMap<>();

    /** HTTP client — 独立实例，超时配置硬编码。 */
    private final HttpClient httpClient;

    public MediaBridgeService(HomeBellProperties props,
                              ObjectMapper mapper,
                              SessionRegistry sessionRegistry) {
        this.props = props;
        this.mapper = mapper;
        this.sessionRegistry = sessionRegistry;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(props.getMediaBridge().getConnectTimeoutMs()))
                .build();
    }

    // ==================== 公开 API（由 MessageRouter 调用） ====================

    /**
     * ACCEPT 后调用 —— 初始化 SFU transport。
     *
     * @return callId 或 null（SFU 禁用 / mediasoup 不可用时走 P2P）
     */
    public String initCallAfterAccept(String phoneDeviceId, String tvDeviceId) {
        HomeBellProperties.MediaBridge cfg = props.getMediaBridge();

        if (!cfg.isEnabled() || "p2p".equalsIgnoreCase(cfg.getMode())) {
            log.info("[SFU] MediaBridge 禁用或 mode=p2p → 走 P2P");
            return null;
        }

        String callId = UUID.randomUUID().toString().substring(0, 16);
        log.info("[SFU] initCallAfterAccept callId={} phone={} tv={}", callId, phoneDeviceId, tvDeviceId);

        try {
            // 1. 创建 router（mediasoup 内部：相当于一次通话的媒体路由表）
            JsonNode initResp = post(cfg.getUrl() + "/sfu/call/init", Map.of(
                    "callId", callId,
                    "consumerResolution", cfg.getOutputResolution(),
                    "consumerBitrateKbps", cfg.getOutputBitrateKbps()
            ));

            // 2. 创建 phone ProducerTransport（上行 ProducerTransport）
            JsonNode prodResp = post(cfg.getUrl() + "/sfu/call/" + callId + "/producer-transport",
                    Map.of("deviceId", phoneDeviceId));

            // 3. 创建 tv ConsumerTransport（下行 ConsumerTransport + ffmpeg 转码 pipe）
            JsonNode consResp = post(cfg.getUrl() + "/sfu/call/" + callId + "/consumer-transport",
                    Map.of("deviceId", tvDeviceId, "targetBitrateKbps", cfg.getOutputBitrateKbps()));

            // 4. 缓存 session
            CallSession session = new CallSession(callId, phoneDeviceId, tvDeviceId, prodResp, consResp);
            activeCalls.put(callId, session);

            // 5. 下发 transport 参数
            sendTransportConfig(phoneDeviceId, "producer", prodResp, callId);
            sendTransportConfig(tvDeviceId, "consumer", consResp, callId);

            log.info("[SFU] 初始化成功 callId={} producerTransport={} consumerTransport={}",
                    callId, prodResp.path("id").asText("?"), consResp.path("id").asText("?"));
            return callId;

        } catch (Exception e) {
            log.warn("[SFU] mediasoup sidecar 不可用 → 降级走 P2P。原因: {}", e.getMessage());
            cleanup(callId);
            return null;
        }
    }

    /** HANGUP 后释放 callId 资源。 */
    public void hangup(String callId) {
        if (callId == null) return;
        CallSession s = activeCalls.remove(callId);
        if (s == null) return;
        log.info("[SFU] hangup callId={}", callId);
        try {
            post(props.getMediaBridge().getUrl() + "/sfu/call/" + callId + "/hangup", Map.of());
        } catch (Exception e) {
            log.debug("[SFU] hangup 释放失败（忽略）: {}", e.getMessage());
        }
    }

    /** 根据任一 deviceId 查找活跃的 callSession（用于 HANGUP 时反查 callId）。 */
    public CallSession findByDevice(String deviceId) {
        return activeCalls.values().stream()
                .filter(s -> s.phoneDeviceId.equals(deviceId) || s.tvDeviceId.equals(deviceId))
                .findFirst().orElse(null);
    }

    /** 两台设备之间是否有活跃的 SFU call（用于判断 SDP/ICE 消息该忽略还是转发）。 */
    public boolean isCallActiveBetween(String from, String to) {
        return activeCalls.values().stream()
                .anyMatch(s ->
                        (s.phoneDeviceId.equals(from) && s.tvDeviceId.equals(to)) ||
                        (s.phoneDeviceId.equals(to) && s.tvDeviceId.equals(from)));
    }

    // ==================== 内部实现（直接用 SessionRegistry 转发，不依赖 MessageRouter） ====================

    private void sendTransportConfig(String deviceId, String role, JsonNode transportParams, String callId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("callId", callId);
        payload.put("role", role);  // "producer" (phone) | "consumer" (tv)
        payload.put("mediasoupWsUrl", props.getMediaBridge().getWsUrl());
        payload.put("transport", mapper.convertValue(transportParams, Map.class));

        SignalingMessage msg = SignalingMessage.of(MessageType.MEDIA_TRANSPORT_CONFIG, "server", deviceId, payload);
        send(msg);
    }

    /** 直接转发 —— SessionRegistry 找 session + WebSocketSession synchronized 发送。 */
    private void send(SignalingMessage msg) {
        String targetDeviceId = msg.getTo();
        WebSocketSession target = sessionRegistry.getSession(targetDeviceId);
        if (target == null || !target.isOpen()) {
            log.warn("[SFU] 目标 '{}' 不在线 — 无法下发 MEDIA_TRANSPORT_CONFIG", targetDeviceId);
            return;
        }
        try {
            String json = mapper.writeValueAsString(msg);
            synchronized (target) {
                target.sendMessage(new TextMessage(json));
            }
            log.debug("[SFU] 下发 OK: → {} type={}", targetDeviceId, msg.getType());
        } catch (Exception e) {
            log.warn("[SFU] 下发给 '{}' 失败: {}", targetDeviceId, e.getMessage());
        }
    }

    private void cleanup(String callId) {
        activeCalls.remove(callId);
        try { post(props.getMediaBridge().getUrl() + "/sfu/call/" + callId + "/hangup", Map.of()); }
        catch (Exception ignored) {}
    }

    private JsonNode post(String url, Map<String, Object> body) throws Exception {
        String json = mapper.writeValueAsString(body);
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofMillis(props.getMediaBridge().getReadTimeoutMs()))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();

        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new RuntimeException("mediasoup 返回 HTTP " + resp.statusCode() + " url=" + url);
        }
        return mapper.readTree(resp.body());
    }

    // ==================== Session 数据类 ====================

    public static class CallSession {
        public final String callId;
        public final String phoneDeviceId;
        public final String tvDeviceId;
        public final JsonNode producerTransport;
        public final JsonNode consumerTransport;
        public final long createdAt = System.currentTimeMillis();

        public CallSession(String callId, String phone, String tv, JsonNode prod, JsonNode cons) {
            this.callId = callId;
            this.phoneDeviceId = phone;
            this.tvDeviceId = tv;
            this.producerTransport = prod;
            this.consumerTransport = cons;
        }
    }
}
