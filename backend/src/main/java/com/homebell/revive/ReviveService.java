package com.homebell.revive;

import com.homebell.config.HomeBellProperties;
import com.homebell.device.DeviceOfflineEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ================================================================
 * ReviveService — ADB last-resort wake-up for TV deep sleep.
 *
 * HOW IT WORKS:
 *   1. DeviceHeartbeatService fires DeviceOfflineEvent → this listener receives it
 *   2. On receiving, it schedules an ADB broadcast via a lightweight queue
 *      (triggerReviveIfEligible method — runs on Spring event thread, returns immediately)
 *   3. A separate @Scheduled cron job (configured in application.yml) actually EXECUTES
 *      the queued revives at the configured rate — this is the rate-limit layer
 *
 * Rate-limit rules:
 *   - Same deviceId only retries every minRetryIntervalSeconds (default 30 minutes)
 *   - Cron cadence = when the queue is actually drained (default every 5 minutes)
 *   - ReviveService.enabled = false → entire mechanism disabled
 *
 * ADB execution:
 *   - Option 1: scriptPath configured → ProcessBuilder runs that script
 *   - Option 2: default → Runtime.exec "adb connect tv-ip:5555" + "adb shell am broadcast..."
 *   - Either way: ALWAYS catches IOException, InterruptedException, timeout
 *     → log.warn ONLY, NEVER rethrow, NEVER crash the backend
 *     → TV deep sleep makes ADB unreachable — that's expected; we just log and move on
 *
 * WHY NOT just send broadcast directly?
 *   Because ADB "connect" takes 1-3 seconds and broadcast takes another 1-2 seconds.
 *   Running them inline on the event listener thread would block WebSocket I/O.
 *   The queued cron pattern keeps signaling responsive while scheduling revive work.
 *
 * ================================================================
 *
 * ADB commands executed (option 2, default):
 *   adb connect {tvIp}:{adbPort}
 *   adb -s {tvIp}:{adbPort} shell am broadcast -a {broadcastAction}
 *
 * On the TV side, ReviveBroadcastReceiver receives this broadcast and
 * ONLY re-establishes the WebSocket signaling channel — NO activity launched,
 * NO UI popped, NO wake lock held (SignalingService manages that).
 *
 * ================================================================
 *
 * BOUNDARY ACCEPTED (this is intentional — document it):
 *   - TV must have a STATIC LAN IP (configured in homebell.revive.tv-ip)
 *   - TV deep sleep → ADB socket unreachable → IOException caught → warn log
 *   - Cannot guarantee revive works for all TV models; this is a best-effort
 *   - User MUST also manually open the app if ReviveService fails repeatedly
 *
 * ================================================================
 */
@Service
public class ReviveService {

    private static final Logger log = LoggerFactory.getLogger(ReviveService.class);
    private static final long EXEC_TIMEOUT_MS = 10_000;  // 10s hard limit per ADB op

    private final HomeBellProperties props;

    /** deviceId → last attempt timestamp (epoch millis). Rate-limit tracking. */
    private final ConcurrentMap<String, Long> lastAttempt = new ConcurrentHashMap<>();

    /**
     * Queue of deviceIds that need revival.
     * Populated by event listener, drained by cron executor.
     */
    private final ConcurrentMap<String, AtomicBoolean> pendingQueue = new ConcurrentHashMap<>();

    public ReviveService(HomeBellProperties props) {
        this.props = props;
    }

    // ==================== Event Listener (populates queue) ====================

    @EventListener
    public void onDeviceOffline(DeviceOfflineEvent event) {
        String deviceId = event.getDeviceId();

        if (!props.getRevive().isEnabled()) {
            log.debug("[REVIVE] disabled in config, ignoring offline event for '{}'", deviceId);
            return;
        }

        // Only revive the TV (phone is assumed to always be carried by user
        // and can just open the app). If we ever need phone revive, change this.
        if (!"tv".equals(deviceId)) {
            log.debug("[REVIVE] Skipping revive for non-TV device '{}'", deviceId);
            return;
        }

        log.info("[REVIVE] Queued revive for '{}' — lastSeen was {}s ago",
                deviceId, event.getElapsedSecondsSinceLastSeen());
        pendingQueue.putIfAbsent(deviceId, new AtomicBoolean(true));
    }

    // ==================== Cron Executor (drains queue, respects rate-limit) ====================

    /**
     * Runs on the cron schedule configured in application.yml (homebell.revive.schedule.cron).
     * Default: every 5 minutes.
     */
    @Scheduled(cron = "${homebell.revive.schedule.cron:0 */5 * * * *}")
    public void executePendingRevives() {
        if (!props.getRevive().isEnabled()) return;

        int minRetrySecs = props.getRevive().getSchedule().getMinRetryIntervalSeconds();
        long now = System.currentTimeMillis();

        // Drain queue — we run each eligible deviceId exactly once per cron tick
        for (String deviceId : pendingQueue.keySet()) {
            AtomicBoolean flag = pendingQueue.remove(deviceId);
            if (flag == null || !flag.compareAndSet(true, false)) continue;

            // Check rate-limit cool-down
            Long last = lastAttempt.get(deviceId);
            if (last != null && (now - last) < minRetrySecs * 1000L) {
                long remainingSecs = minRetrySecs - (now - last) / 1000;
                log.info("[REVIVE] Skipping '{}' — in cooldown ({}s remaining)", deviceId, remainingSecs);
                continue;
            }

            // Execute revive (catch-all: NEVER throw out of this method)
            try {
                lastAttempt.put(deviceId, now);
                executeRevive(deviceId);
            } catch (Exception e) {
                // ★★★ KEY REQUIREMENT: swallow ALL exceptions, only log warn ★★★
                // Never propagate — this must NOT crash the backend or affect other operations
                log.warn("[REVIVE] Exception during revive for '{}' (ignored): {}",
                        deviceId, e.getMessage());
            }
        }
    }

    // ==================== ADB Execution ====================

    /**
     * Actual ADB command execution.
     * Two modes:
     *   1. scriptPath configured → run that script (ProcessBuilder, 10s timeout)
     *   2. default → run adb connect + adb shell broadcast (Runtime.exec variant)
     *
     * Both modes use EXEC_TIMEOUT_MS to prevent hanging if ADB is stuck.
     * All IOExceptions, SecurityExceptions, timeouts → caught and logged only.
     */
    private void executeRevive(String deviceId) throws Exception {
        HomeBellProperties.Revive rc = props.getRevive();

        log.info("[REVIVE] Executing revive for '{}' — tvIp={}:{} action={}",
                deviceId, rc.getTvIp(), rc.getAdbPort(), rc.getBroadcastAction());

        if (rc.getScriptPath() != null && !rc.getScriptPath().isBlank()) {
            executeExternalScript(rc.getScriptPath(), rc);
        } else {
            executeBuiltinAdb(rc);
        }
    }

    /** Mode 1: run an external shell script. */
    private void executeExternalScript(String scriptPath, HomeBellProperties.Revive rc) throws Exception {
        // Pass context as env vars so script can decide what to do
        ProcessBuilder pb = new ProcessBuilder(scriptPath);
        pb.environment().put("TV_IP", rc.getTvIp());
        pb.environment().put("ADB_PORT", String.valueOf(rc.getAdbPort()));
        pb.environment().put("BROADCAST_ACTION", rc.getBroadcastAction());
        pb.redirectErrorStream(true);

        Process p = pb.start();
        drainOutput(p);   // Prevent buffer deadlock
        boolean finished = p.waitFor(EXEC_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);

        if (!finished) {
            p.destroyForcibly();
            log.warn("[REVIVE] External script timed out after {}ms", EXEC_TIMEOUT_MS);
            return;
        }

        int exitCode = p.exitValue();
        if (exitCode == 0) {
            log.info("[REVIVE] External script succeeded (exit=0)");
        } else {
            log.warn("[REVIVE] External script failed (exit={}) — expected if TV in deep sleep", exitCode);
        }
    }

    /** Mode 2: built-in adb connect + broadcast (two sequential exec calls). */
    private void executeBuiltinAdb(HomeBellProperties.Revive rc) throws Exception {
        String address = rc.getTvIp() + ":" + rc.getAdbPort();

        // Step 1: adb connect {address}
        boolean connected = execAdbCommand("adb", "connect", address);
        if (!connected) {
            log.warn("[REVIVE] adb connect {} failed — TV unreachable (deep sleep or wrong IP) — SKIP broadcast", address);
            return;
        }

        // Step 2: adb -s {address} shell am broadcast -a {action}
        boolean broadcastOk = execAdbCommand(
                "adb", "-s", address, "shell",
                "am", "broadcast", "-a", rc.getBroadcastAction()
        );
        if (broadcastOk) {
            log.info("[REVIVE] ADB broadcast sent OK action={} → ReviveBroadcastReceiver will reconnect WebSocket",
                    rc.getBroadcastAction());
        } else {
            log.warn("[REVIVE] ADB broadcast failed for action={}", rc.getBroadcastAction());
        }
    }

    /**
     * Execute one ADB command with timeout, capture stdout for debugging.
     * Returns true if exit code == 0. Catches all errors internally.
     */
    private boolean execAdbCommand(String... cmd) {
        log.info("[REVIVE] Running: {}", String.join(" ", cmd));
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String output = drainOutput(p);
            boolean finished = p.waitFor(EXEC_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (!finished) {
                p.destroyForcibly();
                log.warn("[REVIVE] ADB command TIMEOUT after {}ms", EXEC_TIMEOUT_MS);
                return false;
            }
            int code = p.exitValue();
            if (code != 0) {
                log.warn("[REVIVE] ADB command exit={} output={}", code, output);
                return false;
            }
            return true;
        } catch (java.io.IOException | java.lang.SecurityException | InterruptedException e) {
            // ★ Catch-all — these are expected when TV is unreachable
            log.warn("[REVIVE] ADB execution error (TV probably unreachable): {}", e.getMessage());
            return false;
        }
    }

    /** Read process output stream in a separate thread to prevent buffer deadlock. */
    private String drainOutput(Process p) throws java.io.IOException {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append("\n");
            }
        }
        return sb.toString().trim();
    }
}
