package com.homebell;

import com.homebell.config.HomeBellProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * HomeBell Backend — Signaling Server + SFU Media Bridge.
 *
 * 无状态信令：WebSocket /ws 端点处理 REGISTER/HEARTBEAT/CALL 等 14 种消息。
 * SFU 半中继：可选 mediasoup sidecar（方案1下行转码，自动降级 P2P）。
 * Redis 心跳：自动 TTL 过期 + 本地 ConcurrentHashMap 降级（Redis 挂了不炸）。
 */
@SpringBootApplication
@EnableScheduling
public class HomeBellApplication {

    public static void main(String[] args) {
        var ctx = SpringApplication.run(HomeBellApplication.class, args);

        // 启动完成 → 打印解析后的配置 — 运维一眼可见
        HomeBellProperties props = ctx.getBean(HomeBellProperties.class);
        props.logStartupConfig();
    }
}
