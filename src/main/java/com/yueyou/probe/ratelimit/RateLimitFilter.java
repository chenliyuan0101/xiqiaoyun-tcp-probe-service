package com.yueyou.probe.ratelimit;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 限流过滤器：在请求进入 Spring MVC **之前**判定，超限直接返回 429。
 *
 * <p>判定顺序是**先 IP、后全局**：
 * <ul>
 *   <li>先按 IP 判，单个客户端刷量时只消耗它自己的额度，不会挤占别人的全局配额；</li>
 *   <li>再按全局判，兜住"多 IP 分布式刷"这种绕不过去的情况。</li>
 * </ul>
 *
 * <p>放在 Filter 而不是 Interceptor，是因为路径写错、参数非法的请求也应消耗配额，
 * 否则可以用无效请求免费刷接口。
 *
 * <p>注意：Filter 在 DispatcherServlet 之外，{@code @RestControllerAdvice} 接不到这里，
 * 所以 429 的响应体必须自己写。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class RateLimitFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);

    private static final String SCOPE_IP = "ip";
    private static final String SCOPE_GLOBAL = "global";

    private final IpRateLimiter ipLimiter;
    private final GlobalRateLimiter globalLimiter;
    private final RateLimitProperties properties;

    /**
     * 不计入配额的路径前缀。
     *
     * <p>接口文档与健康检查属于运维/调试流量：Swagger UI 一个页面会并发拉十几个静态资源，
     * 如果算进配额，打开文档就会把自己的额度打光（实测过一次）。它们也不是"探测请求"，
     * 自然不该受探测限流约束。
     */
    private static final List<String> EXCLUDED_PREFIXES = List.of(
            "/swagger-ui",
            "/v3/api-docs",
            "/actuator");

    public RateLimitFilter(IpRateLimiter ipLimiter, GlobalRateLimiter globalLimiter, RateLimitProperties properties) {
        this.ipLimiter = ipLimiter;
        this.globalLimiter = globalLimiter;
        this.properties = properties;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!properties.enabled() || isExcluded(request)) {
            chain.doFilter(request, response);
            return;
        }

        String clientIp = resolveClientIp(request);

        Decision ipDecision = ipLimiter.tryAcquire(clientIp);
        if (!ipDecision.allowed()) {
            log.warn("rate limited(ip): ip={}, path={}, retryAfter={}s", clientIp, request.getRequestURI(),
                    ipDecision.retryAfterSeconds());
            writeTooManyRequests(response, ipDecision, SCOPE_IP, properties.qpsPerIp());
            return;
        }

        Decision globalDecision = globalLimiter.tryAcquire();
        if (!globalDecision.allowed()) {
            log.warn("rate limited(global): ip={}, path={}, retryAfter={}s", clientIp, request.getRequestURI(),
                    globalDecision.retryAfterSeconds());
            writeTooManyRequests(response, globalDecision, SCOPE_GLOBAL, properties.globalQps());
            return;
        }

        // 剩余量取两层的最小值：客户端按它自我节流时才不会撞上更紧的那一层
        int remaining = Math.min(ipDecision.remaining(), globalDecision.remaining());
        response.setHeader("X-RateLimit-Limit", String.valueOf(properties.burstPerIp()));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(remaining));

        chain.doFilter(request, response);
    }

    /**
     * 默认只信任连接来源地址；{@code X-Forwarded-For} 可被伪造，
     * 只有在明确部署于可信代理之后、并显式打开开关时才使用。
     */
    private boolean isExcluded(HttpServletRequest request) {
        String path = request.getRequestURI();
        return EXCLUDED_PREFIXES.stream().anyMatch(path::startsWith);
    }

    private String resolveClientIp(HttpServletRequest request) {
        if (properties.trustForwardedFor()) {
            String header = request.getHeader("X-Forwarded-For");
            if (header != null && !header.isBlank()) {
                String first = header.split(",")[0].trim();
                if (!first.isEmpty()) {
                    return first;
                }
            }
        }
        return request.getRemoteAddr();
    }

    private void writeTooManyRequests(HttpServletResponse response, Decision decision, String scope, int qps)
            throws IOException {
        response.setStatus(429);
        response.setHeader("Retry-After", String.valueOf(decision.retryAfterSeconds()));
        response.setHeader("X-RateLimit-Scope", scope);
        response.setHeader("X-RateLimit-Remaining", "0");
        response.setContentType("application/problem+json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());

        String detail = SCOPE_IP.equals(scope)
                ? "per-ip rate limit exceeded: %d req/s per client".formatted(qps)
                : "global rate limit exceeded: %d req/s for this service".formatted(qps);

        String body = """
                {"type":"about:blank","title":"Too Many Requests","status":429,\
                "detail":"%s, retry after %ds","scope":"%s"}"""
                .formatted(detail, decision.retryAfterSeconds(), scope);
        response.getWriter().write(body);
    }
}
