package com.homebell.signaling;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.HashMap;
import java.util.Map;

/**
 * Single signaling message — same JSON schema on both phone and tv WebSocket sessions.
 *
 * JSON Example:
 *   {
 *     "type": "CALL",
 *     "from": "phone",
 *     "to": "tv",
 *     "payload": {},
 *     "timestamp": 1733200000000
 *   }
 *
 * Payload key conventions:
 *   REGISTER:      localIp, publicIp
 *   SDP_OFFER/ANSWER: sdp, sdpType
 *   ICE_CANDIDATE:  candidate, sdpMid, sdpMLineIndex
 *   CALL:           (empty)
 *   HANGUP:         (empty)
 *
 * Pitfall notes (keep these visible):
 *   - Server ONLY routes messages where both "from" and "to" have registered sessions.
 *   - WebSocket Sessions are NOT thread-safe — MessageRouter uses ConcurrentHashMap.
 */
public class SignalingMessage {

    @JsonProperty("type")
    private MessageType type;

    @JsonProperty("from")
    private String from;   // "phone" | "tv"

    @JsonProperty("to")
    private String to;     // target deviceId, nullable for HEARTBEAT/REGISTER

    @JsonProperty("payload")
    private Map<String, Object> payload = new HashMap<>();

    @JsonProperty("timestamp")
    private long timestamp;

    // ===== Constructors =====

    public SignalingMessage() {
        this.timestamp = System.currentTimeMillis();
        this.payload = new HashMap<>();
    }

    public SignalingMessage(MessageType type, String from, String to) {
        this.type = type;
        this.from = from;
        this.to = to;
        this.timestamp = System.currentTimeMillis();
        this.payload = new HashMap<>();
    }

    public SignalingMessage(MessageType type, String from, String to, Map<String, Object> payload) {
        this.type = type;
        this.from = from;
        this.to = to;
        this.payload = payload != null ? payload : new HashMap<>();
        this.timestamp = System.currentTimeMillis();
    }

    // ===== Builder-style helpers (fluent API for cleaner routing code) =====

    public static SignalingMessage of(MessageType type, String from, String to) {
        return new SignalingMessage(type, from, to);
    }

    public static SignalingMessage of(MessageType type, String from, String to, Map<String, Object> payload) {
        return new SignalingMessage(type, from, to, payload);
    }

    public SignalingMessage put(String key, Object value) {
        this.payload.put(key, value);
        return this;
    }

    // ===== Getters & Setters (Jackson needs these) =====

    public MessageType getType() { return type; }
    public void setType(MessageType type) { this.type = type; }

    public String getFrom() { return from; }
    public void setFrom(String from) { this.from = from; }

    public String getTo() { return to; }
    public void setTo(String to) { this.to = to; }

    public Map<String, Object> getPayload() { return payload; }
    public void setPayload(Map<String, Object> payload) { this.payload = payload; }

    public long getTimestamp() { return timestamp; }
    public void setTimestamp(long timestamp) { this.timestamp = timestamp; }

    // ===== Utility =====

    public String toShortLog() {
        return String.format("[SIG] type=%s from=%s to=%s payloadKeys=%s ts=%d",
                type, from, to, payload.keySet(), timestamp);
    }
}
