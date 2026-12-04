package com.homebell.device;

import org.springframework.context.ApplicationEvent;

/**
 * Published when DeviceHeartbeatService detects a device exceeding offlineTimeoutSeconds.
 *
 * Subscribers:
 *   ReviveService — triggers ADB broadcast wake-up (rate-limited by its own cron)
 */
public class DeviceOfflineEvent extends ApplicationEvent {

    private final String deviceId;
    private final long elapsedSecondsSinceLastSeen;

    public DeviceOfflineEvent(Object source, String deviceId, long elapsedSecondsSinceLastSeen) {
        super(source);
        this.deviceId = deviceId;
        this.elapsedSecondsSinceLastSeen = elapsedSecondsSinceLastSeen;
    }

    public String getDeviceId() { return deviceId; }
    public long getElapsedSecondsSinceLastSeen() { return elapsedSecondsSinceLastSeen; }
}
