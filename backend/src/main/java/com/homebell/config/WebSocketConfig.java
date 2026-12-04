package com.homebell.config;

import com.homebell.signaling.SignalingWebSocketHandler;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/**
 * WebSocket endpoint registration.
 *
 * Endpoint: /ws
 * Both phone and tv connect here via: ws://{server-ip}:8080/ws
 * (or wss:// if reverse-proxied behind TLS)
 */
@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    @Autowired
    private  SignalingWebSocketHandler signalingHandler;


    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(signalingHandler, "/ws")
                .setAllowedOrigins("*");  // Home LAN only — no public internet exposure
    }
}
