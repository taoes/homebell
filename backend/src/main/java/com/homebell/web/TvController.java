package com.homebell.web;

import com.homebell.tv.TvControlService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * /api/tv — APP 查询 / 唤起电视端界面。
 *
 *   GET  /api/tv/state → { online, adbOk, foreground, resumed }
 *   POST /api/tv/open  → 通过 ADB 亮屏并启动 TV MainActivity，返回最新 state
 */
@RestController
@RequestMapping("/api/tv")
public class TvController {

    private final TvControlService tvControl;

    public TvController(TvControlService tvControl) {
        this.tvControl = tvControl;
    }

    @GetMapping("/state")
    public Map<String, Object> state() {
        return tvControl.state();
    }

    @RequestMapping("/open")
    public Map<String, Object> open() {
        return tvControl.open();
    }
}
