package com.homebell.core.webrtc.ice

import android.util.Log
import com.homebell.core.config.FeatureFlags
import com.homebell.core.webrtc.RtcIceCandidate

/**
 * =======================================================
 * IceCandidateSorter — prioritize LAN IPv4 → public IPv4 → IPv6 → TURN relay.
 *
 * Why custom sorting?
 *   WebRTC's default ICE candidate ordering already respects type preference,
 *   BUT LAN candidates (local) can get pushed below STUN-derived srflx candidates
 *   because they share the same "host" type priority number. For home P2P,
 *   LAN always wins — zero latency, no NAT traversal needed.
 *
 * =======================================================
 *
 * Sort Priority (highest first):
 *   ┌─────────────────────────────────────────────────────────┐
 *   │ 1. LAN IPv4 host (192.168/10/172.16-31)  → PREFERRED     │
 *   │ 2. Public IPv4 srflx (STUN-discovered)   ← good NAT path│
 *   │ 3. IPv6 (global unicast or unique local) ← slower than LAN│
 *   │ 4. Local IPv4 (127.0.0.1)                ← ignore        │
 *   │ 5. TURN relay                            → LEAST_PREFERRED│
 *   └─────────────────────────────────────────────────────────┘
 *
 * PITFALLS:
 *   - This sorts our OUTGOING candidates (phone → tv via signaling server).
 *     Incoming candidates from the peer go directly to addIceCandidate().
 *   - IPv6 on some LANs is actually SLOWER than IPv4 — test and adjust weights.
 *   - If FeatureFlags.LAN_PREFERRED = false → skip sorting, use default order.
 *   - TURN relay as last resort means "if nothing else works, fallback to relay".
 * =======================================================
 */
object IceCandidateSorter {

    private val tag = "IceSorter"

    // RFC 1918 private ranges
    private val LAN_PREFIXES = listOf(
        "192.168.",  // Class C
        "10.",       // Class A
        "172.16.", "172.17.", "172.18.", "172.19.",
        "172.20.", "172.21.", "172.22.", "172.23.",
        "172.24.", "172.25.", "172.26.", "172.27.",
        "172.28.", "172.29.", "172.30.", "172.31.",
        // IPv6 unique local addresses
        "fd",        // fc00::/7 range starts with fc or fd
        "fc"
    )

    /**
     * Extract ICE candidate TYPE from the candidate string.
     *
     * Format: a=candidate:<foundation> <componentId> <transport> <priority> <connectionAddress> <port> typ <type> ...
     * Examples: "typ host", "typ srflx", "typ relay"
     */
    fun extractCandidateType(candidate: RtcIceCandidate): String {
        val parts = candidate.candidate.split(" ")
        val typIndex = parts.indexOf("typ")
        if (typIndex >= 0 && typIndex + 1 < parts.size) {
            return parts[typIndex + 1]
        }
        return "host"  // default
    }

    /** Sort a list of ICE candidates by priority. Returns NEW sorted list (input unchanged). */
    fun sort(candidates: List<RtcIceCandidate>): List<RtcIceCandidate> {
        if (!FeatureFlags.LAN_PREFERRED || candidates.size <= 1) return candidates

        val sorted = candidates.sortedByDescending { candidate ->
            computePriority(candidate)
        }

        Log.d(tag, "Sorted ${candidates.size} ICE candidates:")
        sorted.forEachIndexed { i, c ->
            val priority = computePriority(c)
            val type = extractCandidateType(c)
            Log.d(tag, "  [$i] priority=$priority type=$type foundation=${c.foundation} " +
                    "addr=${extractAddress(c)}")
        }
        return sorted
    }

    private fun computePriority(candidate: RtcIceCandidate): Int {
        val addr = extractAddress(candidate)
        val type = extractCandidateType(candidate)

        // TURN relay → lowest priority
        if (type == "relay") return 0

        // LAN IPv4 → highest priority
        if (isLanAddress(addr)) return 10000

        // Localhost → ignore
        if (addr.startsWith("127.") || addr == "::1") return -1

        // Public IPv4 (srflx / host on non-LAN IP) → medium
        if (isIPv4(addr)) return 5000

        // IPv6 → lower than LAN IPv4
        if (addr.contains(":")) return 2500

        // Default
        return 1000
    }

    private fun extractAddress(candidate: RtcIceCandidate): String {
        // Candidate address is embedded in candidate.candidate line
        // Format: a=candidate:<foundation> <componentId> <transport> <priority> <connectionAddress> <port> typ <type> ...
        val parts = candidate.candidate.split(" ")
        // Parts index: 0=foundation, 1=componentId, 2=transport, 3=priority, 4=address, 5=port
        if (parts.size > 4) return parts[4]  // connectionAddress
        return ""
    }

    private fun isLanAddress(addr: String): Boolean {
        if (addr.isBlank()) return false
        return LAN_PREFIXES.any { prefix -> addr.startsWith(prefix) }
    }

    private fun isIPv4(addr: String): Boolean {
        if (!addr.contains(".")) return false
        val parts = addr.split(".")
        if (parts.size != 4) return false
        return parts.all { it.isNotEmpty() && it.all { c -> c.isDigit() } }
    }
}
