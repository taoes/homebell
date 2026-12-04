package com.homebell.web;

import com.homebell.device.DeviceRegistry;
import com.homebell.signaling.SessionRegistry;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.socket.WebSocketSession;

import java.util.HashMap;
import java.util.Map;

/**
 * /api/phone — TV 端查询手机端在线状态（发起通话前展示/提示）。
 *
 *   GET /api/phone/state → { online, lastSeen }
 *
 * online 以 WebSocket 会话为准（SessionRegistry），
 * lastSeen 取设备注册表心跳时间（Redis TTL 内即视为活跃）。
 */
@RestController
@RequestMapping("/api/phone")
public class PhoneController {

    private static final String PHONE_DEVICE_ID = "phone";

    private final SessionRegistry sessionRegistry;
    private final DeviceRegistry deviceRegistry;

    public PhoneController(SessionRegistry sessionRegistry, DeviceRegistry deviceRegistry) {
        this.sessionRegistry = sessionRegistry;
        this.deviceRegistry = deviceRegistry;
    }

    @GetMapping("/state")
    public Map<String, Object> state() {
        WebSocketSession session = sessionRegistry.getSession(PHONE_DEVICE_ID);
        boolean online = session != null && session.isOpen();

        Map<String, Object> out = new HashMap<>();
        out.put("online", online);
        out.put("lastSeen", deviceRegistry.getLastSeen(PHONE_DEVICE_ID));
        return out;
    }
}
