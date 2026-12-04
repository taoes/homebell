package com.homebell.web;

import com.homebell.config.HomeBellProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 接口鉴权 —— 保护 /api/**。
 *
 * 请求头二选一：
 *   X-Auth-Token: <token>
 *   Authorization: Bearer <token>
 *
 * Token 来自 homebell.security.api-token，固定不失效。
 * 配置为空时不鉴权（仅便于本地开发）。
 */
@Component
public class ApiTokenFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(ApiTokenFilter.class);

    private final HomeBellProperties props;

    public ApiTokenFilter(HomeBellProperties props) {
        this.props = props;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String path = request.getRequestURI();
        if (!path.startsWith("/api/")) {
            chain.doFilter(request, response);
            return;
        }

        String expected = props.getSecurity().getApiToken();
        if (expected == null || expected.isBlank()) {
            chain.doFilter(request, response);
            return;
        }

        String provided = request.getHeader("X-Auth-Token");
        if (provided == null) {
            String auth = request.getHeader("Authorization");
            if (auth != null && auth.startsWith("Bearer ")) {
                provided = auth.substring(7);
            }
        }

        if (provided != null && MessageDigest.isEqual(
                provided.getBytes(StandardCharsets.UTF_8),
                expected.getBytes(StandardCharsets.UTF_8))) {
            chain.doFilter(request, response);
            return;
        }

        log.warn("[AUTH] 拒绝未授权访问: {} {}", request.getMethod(), path);
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"error\":\"unauthorized\"}");
    }
}
