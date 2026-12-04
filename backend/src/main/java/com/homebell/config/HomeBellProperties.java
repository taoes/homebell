package com.homebell.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import jakarta.annotation.PostConstruct;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * ================================================================
 * HomeBell application config — bound from application.yml "homebell.*"
 *
 * All tunables live here. Defaults are safe for local LAN testing;
 * production deployments should override via application.yml or env vars.
 *
 * HOW TO OVERRIDE:
 *   application.yml:
 *     homebell.device.heartbeat-interval-seconds: 15
 *   Environment variable (Docker):
 *     HOMBELL_DEVICE_HEARTBEAT_INTERVAL_SECONDS=15
 * ================================================================
 */
@Configuration
@ConfigurationProperties(prefix = "homebell")
public class HomeBellProperties {

    private static final Logger log = LoggerFactory.getLogger(HomeBellProperties.class);

    // ================================================================
    // Sub-config objects
    // ================================================================

    private Device device = new Device();
    private Coturn coturn = new Coturn();
    private Revive revive = new Revive();
    private MediaBridge mediaBridge = new MediaBridge();
    private Tv tv = new Tv();
    private Security security = new Security();

    // ================================================================
    // Accessors
    // ================================================================

    public Device getDevice() { return device; }
    public Coturn getCoturn() { return coturn; }
    public Revive getRevive() { return revive; }
    public MediaBridge getMediaBridge() { return mediaBridge; }
    public Tv getTv() { return tv; }
    public Security getSecurity() { return security; }

    /**
     * 接口 Token 初始化：
     *   - 环境变量 HOMBELL_API_TOKEN（或配置文件）已有值 → 直接使用；
     *   - 未配置 → 启动时生成 UUID，并打印到日志（重启后会变化）。
     */
    @PostConstruct
    void initApiToken() {
        String token = security.getApiToken();
        if (token == null || token.isBlank()) {
            token = UUID.randomUUID().toString();
            security.setApiToken(token);
            log.info("[AUTH] 未配置 HOMBELL_API_TOKEN，已自动生成接口 Token: {}", token);
        } else {
            log.info("[AUTH] 使用已配置的接口 Token: {}", token);
        }
    }

    /** Called by Spring after binding — log resolved config so operators can verify at startup. */
    public void logStartupConfig() {
        log.info("[CONFIG] homebell.device.heartbeatIntervalSecs={}", device.getHeartbeatIntervalSeconds());
        log.info("[CONFIG] homebell.device.offlineTimeoutSecs={}", device.getOfflineTimeoutSeconds());
        log.info("[CONFIG] homebell.revive.enabled={} tvIp={} schedule.cron={}",
                revive.isEnabled(), revive.getTvIp(), revive.getSchedule().getCron());
        log.info("[CONFIG] homebell.coturn.stunUrls={} turnUrls={}", coturn.getStunUrls(), coturn.getTurnUrls());
        log.info("[CONFIG] homebell.mediaBridge.enabled={} mode={} url={}",
                mediaBridge.isEnabled(), mediaBridge.getMode(), mediaBridge.getUrl());
        log.info("[CONFIG] homebell.tv.deviceId={} adbSerial={} component={}/{}",
                tv.getDeviceId(), tv.getAdbSerial(), tv.getPackageName(), tv.getActivity());
        log.info("[CONFIG] homebell.security.apiToken={}", security.getApiToken().isBlank() ? "(空)" : "已设置（鉴权开启）");
    }

    // ================================================================
    // Inner classes (each maps to a homebell.* subsection)
    // ================================================================

    /** Device registration + heartbeat config. */
    public static class Device {
        private int heartbeatIntervalSeconds = 20;   // Client heartbeats every 20s
        private int offlineTimeoutSeconds = 60;       // 3x heartbeat = tolerance for jitter
        private int registryTtlSeconds = 120;         // Redis key auto-expiry

        public int getHeartbeatIntervalSeconds() { return heartbeatIntervalSeconds; }
        public void setHeartbeatIntervalSeconds(int v) { this.heartbeatIntervalSeconds = v; }

        public int getOfflineTimeoutSeconds() { return offlineTimeoutSeconds; }
        public void setOfflineTimeoutSeconds(int v) { this.offlineTimeoutSeconds = v; }

        public int getRegistryTtlSeconds() { return registryTtlSeconds; }
        public void setRegistryTtlSeconds(int v) { this.registryTtlSeconds = v; }
    }

    /** Coturn STUN/TURN config — exposed to clients via /api/coturn or in REGISTER response. */
    public static class Coturn {
        private List<String> stunUrls = new ArrayList<>(List.of(
                "stun:stun.l.google.com:19302",
                "stun:stun.miwifi.com:3478"
        ));
        private List<String> turnUrls = new ArrayList<>(List.of(
                "turn:coturn.local:3478?transport=udp"
        ));
        private String turnUsername = "homebell";
        // 由部署方通过环境变量提供，仓库中不保存真实凭据
        private String turnPassword = "";

        public List<String> getStunUrls() { return stunUrls; }
        public void setStunUrls(List<String> v) { this.stunUrls = v; }

        public List<String> getTurnUrls() { return turnUrls; }
        public void setTurnUrls(List<String> v) { this.turnUrls = v; }

        public String getTurnUsername() { return turnUsername; }
        public void setTurnUsername(String v) { this.turnUsername = v; }

        public String getTurnPassword() { return turnPassword; }
        public void setTurnPassword(String v) { this.turnPassword = v; }
    }

    /**
     * 接口鉴权配置 —— 所有 /api/** 请求需带 X-Auth-Token（或 Authorization: Bearer）。
     * Token 由配置文件固定，永不过期；手机端设置页填写相同的 Token。
     */
    public static class Security {
        private String apiToken = "";

        public String getApiToken() { return apiToken; }
        public void setApiToken(String v) { this.apiToken = v; }
    }

    /**
     * TV remote-control config — APP 通过后端接口检查/唤起 TV 的 Activity。
     *
     * 后端运行在能访问 TV ADB 的机器上（当前为本机 Mac）。
     * adbSerial 形如 <IP>:5555；packageName/activity 用于 am start。
     */
    public static class Tv {
        private String deviceId = "tv";
        // 由环境变量 HOMBELL_TV_ADB_SERIAL 提供，仓库中不写死地址
        private String adbSerial = "";
        private String adbPath = "adb";
        private String packageName = "com.homebell.tv";
        private String activity = "com.homebell.tv.MainActivity";
        private int timeoutMs = 8000;

        public String getDeviceId() { return deviceId; }
        public void setDeviceId(String v) { this.deviceId = v; }

        public String getAdbSerial() { return adbSerial; }
        public void setAdbSerial(String v) { this.adbSerial = v; }

        public String getAdbPath() { return adbPath; }
        public void setAdbPath(String v) { this.adbPath = v; }

        public String getPackageName() { return packageName; }
        public void setPackageName(String v) { this.packageName = v; }

        public String getActivity() { return activity; }
        public void setActivity(String v) { this.activity = v; }

        public int getTimeoutMs() { return timeoutMs; }
        public void setTimeoutMs(int v) { this.timeoutMs = v; }
    }

    /**
     * Revive config — ADB last-resort wake-up for TV.
     *
     * Boundary: TV must have a STATIC LAN IP. Deep sleep may make ADB unreachable
     * → ReviveService catches IOException and only logs warn (never crashes).
     * Frequency-controlled: same deviceId only retries every minRetryIntervalSecs.
     */
    public static class Revive {
        private boolean enabled = true;
        // 由环境变量 HOMBELL_REVIVE_TV_IP 提供，仓库中不写死地址
        private String tvIp = "";
        private int adbPort = 5555;
        private String broadcastAction = "com.homebell.REVIVE_SIGNAL";
        private String scriptPath = "";   // Optional: external shell script path (empty = built-in adb cmds)
        private Schedule schedule = new Schedule();

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean v) { this.enabled = v; }

        public String getTvIp() { return tvIp; }
        public void setTvIp(String v) { this.tvIp = v; }

        public int getAdbPort() { return adbPort; }
        public void setAdbPort(int v) { this.adbPort = v; }

        public String getBroadcastAction() { return broadcastAction; }
        public void setBroadcastAction(String v) { this.broadcastAction = v; }

        public String getScriptPath() { return scriptPath; }
        public void setScriptPath(String v) { this.scriptPath = v; }

        public Schedule getSchedule() { return schedule; }
        public void setSchedule(Schedule v) { this.schedule = v; }

        public static class Schedule {
            /** Cron expression — every 5 minutes by default. */
            private String cron = "0 */5 * * * *";
            /** Min seconds between revive attempts for the same device (cool-down). */
            private int minRetryIntervalSeconds = 1800;  // 30 minutes

            public String getCron() { return cron; }
            public void setCron(String v) { this.cron = v; }

            public int getMinRetryIntervalSeconds() { return minRetryIntervalSeconds; }
            public void setMinRetryIntervalSeconds(int v) { this.minRetryIntervalSeconds = v; }
        }
    }

    /**
     * Media Bridge (mediasoup sidecar) config — 方案 1 SFU 半中继下行转码。
     *
     * 当 ACCEPT 后:
     *   1. MediaBridgeService POST 到 mediasoup /sfu/{deviceId}/transport
     *   2. mediasoup 返回 ProducerTransport（给手机）或 ConsumerTransport（给 TV）参数
     *   3. SpringBoot 把 transport 参数打包成 MEDIA_TRANSPORT_CONFIG 信令下发
     *   4. mediasoup 内部负责 Producer → ffmpeg 转码 → Consumer
     *
     * mode:
     *   "sfu-half"  — 方案 1：只有下行转码，手机只给服务器 1 路上行。TV 只解码。
     *   "sfu-full"  — 方案 2：双向转码。手机能看到 TV 画面。（暂未实现，fallback half）
     *   "p2p"       — 传统 Mesh P2P 模式（保留，coturn + ICE 直连）
     */
    public static class MediaBridge {
        /** 主开关 — false 则完全走 P2P 路径。 */
        private boolean enabled = true;
        private String mode = "sfu-half";
        /** mediasoup sidecar HTTP 地址（SpringBoot 通过它创建 transport）。 */
        private String url = "http://localhost:3000";
        /** mediasoup WebSocket 地址（客户端通过它做 connect/produce/consume）。 */
        private String wsUrl = "ws://localhost:3000/ws";
        /** HTTP client 超时（毫秒）。mediasoup 没起时能快速失败走 P2P 降级。 */
        private int connectTimeoutMs = 1500;
        private int readTimeoutMs = 5000;
        /** 下行转码输出码率（kbps）—— mediasoup pipe to ffmpeg 时用。 */
        private int outputBitrateKbps = 600;
        /** 下行转码分辨率 —— mediasoup pipe to ffmpeg 时用。 */
        private String outputResolution = "1280x720";

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean v) { this.enabled = v; }
        public String getMode() { return mode; }
        public void setMode(String v) { this.mode = v; }
        public String getUrl() { return url; }
        public void setUrl(String v) { this.url = v; }
        public String getWsUrl() { return wsUrl; }
        public void setWsUrl(String v) { this.wsUrl = v; }
        public int getConnectTimeoutMs() { return connectTimeoutMs; }
        public void setConnectTimeoutMs(int v) { this.connectTimeoutMs = v; }
        public int getReadTimeoutMs() { return readTimeoutMs; }
        public void setReadTimeoutMs(int v) { this.readTimeoutMs = v; }
        public int getOutputBitrateKbps() { return outputBitrateKbps; }
        public void setOutputBitrateKbps(int v) { this.outputBitrateKbps = v; }
        public String getOutputResolution() { return outputResolution; }
        public void setOutputResolution(String v) { this.outputResolution = v; }
    }
}
