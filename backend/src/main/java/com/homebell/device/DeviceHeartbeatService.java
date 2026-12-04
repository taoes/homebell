package com.homebell.device;

import com.homebell.config.HomeBellProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.Set;

/**
 * Heartbeat scanner — runs periodically to detect offline devices.
 *
 * Strategy:
 *   1. SCAN Redis for all device:* keys
 *   2. Read "lastSeen" from each Hash
 *   3. If elapsed > offlineTimeoutSeconds → fire DeviceOfflineEvent
 *
 * Who handles DeviceOfflineEvent?
 *   → ReviveService.java  (last-resort ADB wake-up for TV)
 *
 * Why not just rely on Redis TTL expiry?
 *   Redis TTL fires at exact expiry time — but the cron-driven scan here
 *   is what triggers ReviveService. Redis TTL ALSO deletes the key, so
 *   this scan sees the device is "gone" (lastSeen older than threshold)
 *   BEFORE the Redis key actually expires (we give it 2x offlineTimeout
 *   grace before firing the offline event).
 */
@Service
public class DeviceHeartbeatService {

    private static final Logger log = LoggerFactory.getLogger(DeviceHeartbeatService.class);

    private final DeviceRegistry registry;
    private final HomeBellProperties props;
    private final ApplicationEventPublisher eventPublisher;

    public DeviceHeartbeatService(DeviceRegistry registry,
                                  HomeBellProperties props,
                                  ApplicationEventPublisher eventPublisher) {
        this.registry = registry;
        this.props = props;
        this.eventPublisher = eventPublisher;
    }

    /**
     * Scan all known devices and fire offline event for any that exceed the timeout.
     * Runs at fixedDelay = 10s (fast enough to catch offline quickly).
     *
     * Note: This is DIFFERENT from the revive cron (which is configured in
     * application.yml). This scan is frequent and light; the revive cron in
     * ReviveService controls actual ADB wake-up rate-limiting.
     */
    @Scheduled(fixedDelay = 10_000)
    public void scanDeviceOnlineState() {
        try {
            doScan();
        } catch (Exception e) {
            // ★ Catch-all — 心跳扫描永不炸掉 scheduled executor
            log.warn("[HEARTBEAT] scan 异常（忽略）: {}", e.getMessage());
        }
    }

    private void doScan() {
        Set<String> deviceIds = registry.allDeviceIds();
        if (deviceIds.isEmpty()) {
            log.trace("[HEARTBEAT] 暂无可追踪设备");
            return;
        }

        long now = System.currentTimeMillis();
        int timeoutSeconds = props.getDevice().getOfflineTimeoutSeconds();

        for (String deviceId : deviceIds) {
            long lastSeen = registry.getLastSeen(deviceId);
            if (lastSeen < 0) continue;

            long elapsedSecs = (now - lastSeen) / 1000;

            if (elapsedSecs > timeoutSeconds) {
                log.warn("[HEARTBEAT] 设备 '{}' OFFLINE — lastSeen={} elapsed={}s (timeout={}s)",
                        deviceId, lastSeen, elapsedSecs, timeoutSeconds);
                eventPublisher.publishEvent(new DeviceOfflineEvent(this, deviceId, elapsedSecs));
            } else {
                log.trace("[HEARTBEAT] 设备 '{}' ONLINE — elapsed={}s", deviceId, elapsedSecs);
            }
        }
    }
}
