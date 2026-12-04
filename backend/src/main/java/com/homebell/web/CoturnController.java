package com.homebell.web;

import com.homebell.config.HomeBellProperties;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * /api/coturn —— 客户端拉取 STUN/TURN 凭据。
 *
 * 客户端启动 REGISTER 之前调一次，缓存到进程内存。
 * 后续 ICE 候选生成时直接用，不会频繁请求。
 *
 * ⚠️ 简单 REST，无鉴权 —— 这是内网自用的 HomeBell，不用安全复杂化。
 * 如果部署到公网，建议加 Bearer token 或用 mTLS。
 */
@RestController
@RequestMapping("/api")
public class CoturnController {

    private final HomeBellProperties props;

    public CoturnController(HomeBellProperties props) {
        this.props = props;
    }

    @GetMapping("/coturn")
    public Map<String, Object> coturn() {
        HomeBellProperties.Coturn c = props.getCoturn();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("stunUrls", c.getStunUrls());
        result.put("turnUrls", c.getTurnUrls());
        result.put("turnUsername", c.getTurnUsername());
        result.put("turnPassword", c.getTurnPassword());
        result.put("mediaBridgeWsUrl", props.getMediaBridge().getWsUrl());
        result.put("mediaBridgeMode", props.getMediaBridge().getMode());
        return result;
    }
}
