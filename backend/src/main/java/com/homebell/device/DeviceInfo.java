package com.homebell.device;

/**
 * Device info DTO — stored in Redis as Hash, key = "device:{deviceId}".
 *
 * Redis Hash fields:
 *   localIp    → <设备局域网 IP>
 *   publicIp   → 1.2.3.4
 *   lastSeen   → epoch millis (updated by each heartbeat)
 *
 * TTL: set by DeviceRegistry.renewHeartbeat() on each heartbeat.
 *     Default 120s — auto-expires if no heartbeats.
 */
public class DeviceInfo {
    private String deviceId;
    private String localIp;
    private String publicIp;
    private long lastSeen;

    public DeviceInfo() {}

    public DeviceInfo(String deviceId, String localIp, String publicIp) {
        this.deviceId = deviceId;
        this.localIp = localIp;
        this.publicIp = publicIp;
        this.lastSeen = System.currentTimeMillis();
    }

    // Getters & Setters
    public String getDeviceId() { return deviceId; }
    public void setDeviceId(String v) { this.deviceId = v; }

    public String getLocalIp() { return localIp; }
    public void setLocalIp(String v) { this.localIp = v; }

    public String getPublicIp() { return publicIp; }
    public void setPublicIp(String v) { this.publicIp = v; }

    public long getLastSeen() { return lastSeen; }
    public void setLastSeen(long v) { this.lastSeen = v; }

    public long getElapsedSecondsSinceLastSeen() {
        return (System.currentTimeMillis() - lastSeen) / 1000;
    }

    @Override
    public String toString() {
        return String.format("Device[id=%s local=%s public=%s lastSeen=%d]",
                deviceId, localIp, publicIp, lastSeen);
    }
}
