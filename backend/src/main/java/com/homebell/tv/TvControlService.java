package com.homebell.tv;

import com.homebell.config.HomeBellProperties;
import com.homebell.signaling.SessionRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * TvControlService — 通过 ADB 检查 / 唤起 TV 的 HomeBell Activity。
 *
 * 用途：手机端呼叫前先问后端 TV 是否在前台；
 *      不在前台则由后端通过 ADB 把 Activity 拉到前台，再发起呼叫。
 *
 * 前提：后端所在机器能执行 adb 且能连到 TV（adb connect <serial>）。
 */
@Service
public class TvControlService {

    private static final Logger log = LoggerFactory.getLogger(TvControlService.class);

    /** 从 dumpsys 的 mResumedActivity 行里提取组件名，如 com.homebell.tv/.MainActivity */
    private static final Pattern COMPONENT = Pattern.compile("([\\w.]+)/([\\w.$]+)");

    private final HomeBellProperties props;
    private final SessionRegistry sessionRegistry;

    public TvControlService(HomeBellProperties props, SessionRegistry sessionRegistry) {
        this.props = props;
        this.sessionRegistry = sessionRegistry;
    }

    /**
     * TV 当前状态：
     *   online      WebSocket 是否在线
     *   reachable   ADB 是否可达（不可达 ≈ 关机/断网）
     *   poweredOff  启发式：ADB 不可达且 WebSocket 离线 ≈ 已关机
     *   screenState on | off | dozing | unknown
     *   locked      是否锁屏
     *   foreground  HomeBell 是否在前台
     */
    public Map<String, Object> state() {
        HomeBellProperties.Tv tv = props.getTv();
        boolean online = sessionRegistry.isOnline(tv.getDeviceId());

        String powerDump = execAdb(tv, "shell", "dumpsys", "power");
        boolean adbOk = powerDump != null;
        String screenState = parseScreenState(powerDump);
        boolean screenOn = "on".equals(screenState);

        boolean locked = adbOk && isLocked(tv);
        String resumed = adbOk ? resumedActivity(tv) : null;   // null = adb 不可用
        boolean foreground = resumed != null && resumed.contains(tv.getPackageName());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("deviceId", tv.getDeviceId());
        result.put("online", online);
        result.put("reachable", adbOk);
        result.put("adbOk", adbOk);
        result.put("poweredOff", !adbOk && !online);
        result.put("screenState", screenState);
        result.put("screenOn", screenOn);
        result.put("locked", locked);
        result.put("foreground", foreground);
        result.put("resumed", resumed == null ? "" : resumed);
        return result;
    }

    /**
     * 通过 ADB 启动 TV 的 MainActivity，然后返回最新状态。
     * ⚠️ 屏幕息屏（Asleep/Dozing）时拒绝打开，也不会主动亮屏。
     */
    public Map<String, Object> open() {
        HomeBellProperties.Tv tv = props.getTv();
        String component = tv.getPackageName() + "/" + tv.getActivity();

        Boolean screen = screenOn(tv);
        if (screen == null) {
            Map<String, Object> result = new LinkedHashMap<>(state());
            result.put("ok", false);
            result.put("error", "adb_unavailable");
            result.put("component", component);
            return result;
        }
        if (!screen) {
            log.info("[TV] 屏幕息屏 → 拒绝打开 Activity");
            Map<String, Object> result = new LinkedHashMap<>(state());
            result.put("ok", false);
            result.put("screenOn", false);
            result.put("error", "screen_off");
            result.put("component", component);
            return result;
        }

        String output = execAdb(tv, "shell", "am", "start", "-n", component);
        boolean ok = output != null && !output.toLowerCase().contains("error");
        log.info("[TV] am start {} -> ok={} output={}", component, ok, output);

        // 给 Activity 一点启动时间
        try {
            Thread.sleep(600);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        Map<String, Object> result = new LinkedHashMap<>(state());
        result.put("ok", ok);
        result.put("component", component);
        return result;
    }

    // ==================== ADB helpers ====================

    /** 屏幕是否亮着；adb 不可用返回 null。 */
    private Boolean screenOn(HomeBellProperties.Tv tv) {
        String out = execAdb(tv, "shell", "dumpsys", "power");
        if (out == null) return null;
        String s = parseScreenState(out);
        if ("on".equals(s)) return true;
        if ("off".equals(s) || "dozing".equals(s)) return false;
        return null;
    }

    private String parseScreenState(String powerDump) {
        if (powerDump == null) return "unknown";
        if (powerDump.contains("mWakefulness=Awake")) return "on";
        if (powerDump.contains("mWakefulness=Dozing")) return "dozing";
        if (powerDump.contains("mWakefulness=Asleep")) return "off";
        if (powerDump.contains("Display Power: state=ON")) return "on";
        if (powerDump.contains("Display Power: state=OFF")) return "off";
        return "unknown";
    }

    /** 是否锁屏（dumpsys trust 的 deviceLocked）。 */
    private boolean isLocked(HomeBellProperties.Tv tv) {
        String trust = execAdb(tv, "shell", "dumpsys", "trust");
        if (trust == null) return false;
        if (trust.contains("deviceLocked=1")) return true;
        if (trust.contains("deviceLocked=0")) return false;
        return false;
    }

    /** 返回 mResumedActivity 的组件名；adb 不可用返回 null。 */
    private String resumedActivity(HomeBellProperties.Tv tv) {
        String out = execAdb(tv, "shell", "dumpsys", "activity", "activities");
        if (out == null) return null;
        for (String line : out.split("\n")) {
            if (line.contains("mResumedActivity") || line.contains("ResumedActivity:")) {
                Matcher m = COMPONENT.matcher(line);
                if (m.find()) return m.group(1) + "/" + m.group(2);
                return line.trim();
            }
        }
        return "";
    }

    /** 执行一条 adb 命令；失败（超时/设备不在线）返回 null。 */
    private String execAdb(HomeBellProperties.Tv tv, String... args) {
        // 网络 ADB 先确保连接（已连接时是毫秒级）
        if (tv.getAdbSerial().contains(":")) {
            runAdb(tv, List.of("connect", tv.getAdbSerial()));
        }
        List<String> cmd = new ArrayList<>();
        cmd.add("-s");
        cmd.add(tv.getAdbSerial());
        for (String a : args) cmd.add(a);
        return runAdb(tv, cmd);
    }

    private String runAdb(HomeBellProperties.Tv tv, List<String> args) {
        List<String> cmd = new ArrayList<>();
        cmd.add(tv.getAdbPath());
        cmd.addAll(args);

        Process p = null;
        try {
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            if (!p.waitFor(tv.getTimeoutMs(), TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                log.warn("[TV] adb 超时: {}", String.join(" ", cmd));
                return null;
            }
            String lower = output.toLowerCase();
            if (lower.contains("device not found") || lower.contains("device offline")
                    || lower.contains("no devices") || lower.contains("cannot connect")) {
                log.warn("[TV] adb 设备不可用: {} -> {}", String.join(" ", cmd), output);
                return null;
            }
            return output;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("[TV] adb 执行失败: {} -> {}", String.join(" ", cmd), e.getMessage());
            return null;
        } finally {
            if (p != null && p.isAlive()) p.destroyForcibly();
        }
    }
}
