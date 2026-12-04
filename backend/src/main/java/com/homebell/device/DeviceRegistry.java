package com.homebell.device;

import com.homebell.config.HomeBellProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketSession;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

/**
 * Device Registry — Redis 持久 + 本地内存降级。
 *
 * ⚠️ Redis 不可用时自动降级：
 *   所有 Redis 操作 catch RedisConnectionFailureException，
 *   降级到本地 ConcurrentHashMap（进程内），保证后端无 Redis 也能跑。
 *   Redis 恢复后自动回到 Redis 读写（不会强制重建）。
 *
 * Redis key scheme:
 *   device:{deviceId}  (Hash)  — localIp, publicIp, lastSeen
 *   TTL: registryTtlSeconds (默认 120s)
 */
@Component
public class DeviceRegistry {

    private static final Logger log = LoggerFactory.getLogger(DeviceRegistry.class);
    private static final String KEY_PREFIX = "device:";

    private final RedisTemplate<String, String> redis;
    private final HomeBellProperties props;

    /** 本地降级层 — Redis 挂了就全走这里。 */
    private final ConcurrentMap<String, LocalEntry> localFallback = new ConcurrentHashMap<>();

    /** Redis 是否最近可用（用于决定打 error 还是 debug）。volatile 保证可见性。 */
    volatile boolean redisHealthy = true;
    private long lastRedisFailMs = 0;

    public DeviceRegistry(RedisTemplate<String, String> redis, HomeBellProperties props) {
        this.redis = redis;
        this.props = props;
    }

    private String keyFor(String deviceId) { return KEY_PREFIX + deviceId; }

    /** 标记 Redis 异常，间隔 60s 才重新升级。 */
    private void onRedisFail() {
        redisHealthy = false;
        lastRedisFailMs = System.currentTimeMillis();
    }

    /** 判断是否应该打 error（首次失败或 Redis 刚恢复又挂）。 */
    private void logLevelForRedisFail() {
        long now = System.currentTimeMillis();
        if (now - lastRedisFailMs < 5_000) {
            log.warn("[REGISTRY] Redis 不可用 — 走本地降级（最近已挂）");
        } else {
            log.error("[REGISTRY] Redis 不可用 — 走本地降级");
        }
    }

    // ==================== Public API ====================

    /** REGISTER 时写入。Redis + 本地各一份。 */
    public void register(String deviceId, WebSocketSession session) {
        String now = String.valueOf(System.currentTimeMillis());
        String ip = extractIp(session);

        localFallback.put(deviceId, new LocalEntry(ip, "", now));

        try {
            Map<String, String> fields = Map.of("localIp", ip, "publicIp", "", "lastSeen", now);
            redis.opsForHash().putAll(keyFor(deviceId), fields);
            redis.expire(keyFor(deviceId), props.getDevice().getRegistryTtlSeconds(), TimeUnit.SECONDS);
            redisHealthy = true;
            log.info("[REGISTRY] 已注册 '{}' Redis+本地 TTL={}s", deviceId, props.getDevice().getRegistryTtlSeconds());
        } catch (RedisConnectionFailureException e) {
            onRedisFail();
            log.warn("[REGISTRY] Redis 注册失败，本地已写入 '{}'", deviceId);
        }
    }

    /** HEARTBEAT 续期。Redis + 本地。 */
    public void renewHeartbeat(String deviceId) {
        String now = String.valueOf(System.currentTimeMillis());
        localFallback.computeIfPresent(deviceId, (id, e) -> { e.lastSeen = now; return e; });
        // 本地没这个 key（比如 Redis 挂了但设备先连了）也让它能工作
        localFallback.computeIfAbsent(deviceId, id -> new LocalEntry("?", "", now));

        try {
            redis.opsForHash().put(keyFor(deviceId), "lastSeen", now);
            redis.expire(keyFor(deviceId), props.getDevice().getRegistryTtlSeconds(), TimeUnit.SECONDS);
            redisHealthy = true;
        } catch (RedisConnectionFailureException e) {
            onRedisFail();
            log.debug("[REGISTRY] Redis 心跳续期失败，本地已更新 '{}'", deviceId);
        }
    }

    /** 查所有在线 deviceId。Redis keys() 优先，降级走本地。 */
    public Set<String> allDeviceIds() {
        try {
            Set<String> keys = redis.keys(KEY_PREFIX + "*");
            if (keys != null && !keys.isEmpty()) {
                redisHealthy = true;
                return keys.stream()
                        .map(k -> k.substring(KEY_PREFIX.length()))
                        .collect(java.util.stream.Collectors.toSet());
            }
            // Redis 没 key — 看看本地有没有（可能 Redis 刚挂）
        } catch (RedisConnectionFailureException e) {
            onRedisFail();
            logLevelForRedisFail();
        }
        // 降级：本地内存 key
        if (!localFallback.isEmpty()) {
            log.debug("[REGISTRY] 降级查询 — 返回本地 {} 个设备", localFallback.size());
            return localFallback.keySet();
        }
        return Collections.emptySet();
    }

    /** 返回 lastSeen epoch millis，或 -1 如果未知。 */
    public long getLastSeen(String deviceId) {
        try {
            Object raw = redis.opsForHash().get(keyFor(deviceId), "lastSeen");
            if (raw != null) {
                redisHealthy = true;
                return Long.parseLong(raw.toString());
            }
        } catch (RedisConnectionFailureException e) {
            onRedisFail();
        } catch (NumberFormatException ignored) {}
        // 降级：本地
        LocalEntry e = localFallback.get(deviceId);
        if (e != null) {
            try { return Long.parseLong(e.lastSeen); } catch (NumberFormatException ignored) {}
        }
        return -1;
    }

    /** 显式删除。Redis + 本地。 */
    public void remove(String deviceId) {
        localFallback.remove(deviceId);
        try {
            redis.delete(keyFor(deviceId));
        } catch (RedisConnectionFailureException ignored) {}
        log.info("[REGISTRY] 已移除 '{}'", deviceId);
    }

    // ==================== Helpers ====================

    private String extractIp(WebSocketSession session) {
        if (session == null || session.getRemoteAddress() == null) return "unknown";
        return session.getRemoteAddress().getAddress().getHostAddress();
    }

    /** 本地降级 entry — 和 Redis Hash 字段一一对应。 */
    private static class LocalEntry {
        String localIp, publicIp, lastSeen;
        LocalEntry(String localIp, String publicIp, String lastSeen) {
            this.localIp = localIp; this.publicIp = publicIp; this.lastSeen = lastSeen;
        }
    }
}
