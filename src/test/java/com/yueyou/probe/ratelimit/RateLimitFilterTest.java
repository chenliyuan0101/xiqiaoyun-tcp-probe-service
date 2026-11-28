package com.yueyou.probe.ratelimit;

import com.yueyou.probe.config.RateLimitProperties;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 过滤器接入用例：验证 429、响应头、IP 隔离、全局兜底与关闭开关。
 *
 * <p>用 standalone MockMvc 而不是起容器：Filter 一样会被执行，但不需要 Spring 上下文，
 * 每个用例毫秒级。真正的 HTTP 行为由 e2e 那一层负责。
 */
@Tag("stub")
class RateLimitFilterTest {

    private static final String CLIENT_IP = "10.0.0.1";

    @Test
    void allowsRequestsWithinBurst() throws Exception {
        MockMvc mockMvc = mockMvc(properties(true, 2, 2, 100, 100));

        mockMvc.perform(from(CLIENT_IP))
                .andExpect(status().isOk())
                .andExpect(header().string("X-RateLimit-Limit", "2"))
                .andExpect(header().exists("X-RateLimit-Remaining"))
                .andExpect(jsonPath("$.status").value("pong"));

        mockMvc.perform(from(CLIENT_IP)).andExpect(status().isOk());
    }

    @Test
    void returns429ForPerIpLimit() throws Exception {
        MockMvc mockMvc = mockMvc(properties(true, 2, 2, 100, 100));

        mockMvc.perform(from(CLIENT_IP)).andExpect(status().isOk());
        mockMvc.perform(from(CLIENT_IP)).andExpect(status().isOk());

        mockMvc.perform(from(CLIENT_IP))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(header().string("X-RateLimit-Scope", "ip"))
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(content().string(containsString("\"status\":429")))
                .andExpect(content().string(containsString("per-ip rate limit exceeded")))
                .andExpect(content().string(containsString("\"scope\":\"ip\"")));
    }

    @Test
    void returns429ForGlobalLimitEvenWhenEachIpIsUnderItsOwnQuota() throws Exception {
        // 每个 IP 的额度都很宽，但全局桶只有 1：第二个 IP 的第一个请求就应该被全局挡住
        MockMvc mockMvc = mockMvc(properties(true, 100, 100, 1, 1));

        mockMvc.perform(from("10.0.0.1")).andExpect(status().isOk());

        mockMvc.perform(from("10.0.0.2"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("X-RateLimit-Scope", "global"))
                .andExpect(content().string(containsString("global rate limit exceeded")))
                .andExpect(content().string(containsString("\"scope\":\"global\"")));
    }

    @Test
    void isolatesClientsByIp() throws Exception {
        MockMvc mockMvc = mockMvc(properties(true, 2, 1, 100, 100));

        mockMvc.perform(from("10.0.0.1")).andExpect(status().isOk());
        mockMvc.perform(from("10.0.0.1")).andExpect(status().isTooManyRequests());

        mockMvc.perform(from("10.0.0.2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("pong"));
    }

    @Test
    void passesEverythingWhenDisabled() throws Exception {
        MockMvc mockMvc = mockMvc(properties(false, 2, 1, 1, 1));

        for (int i = 0; i < 5; i++) {
            mockMvc.perform(from(CLIENT_IP)).andExpect(status().isOk());
        }
    }

    @Test
    void doesNotLimitDocumentationPaths() throws Exception {
        // 配额压到 1：如果文档路径算配额，第三次就会 429
        MockMvc mockMvc = mockMvc(properties(true, 1, 1, 1, 1));

        for (int i = 0; i < 3; i++) {
            // 这些路径没有对应 Controller，预期 404；关键是"没有被限流成 429"
            mockMvc.perform(get("/doc.html")).andExpect(status().isNotFound());
            mockMvc.perform(get("/webjars/js/app.js")).andExpect(status().isNotFound());
            mockMvc.perform(get("/v3/api-docs")).andExpect(status().isNotFound());
        }

        // 业务路径仍然受限：第 1 次放行，第 2 次拒绝
        mockMvc.perform(from(CLIENT_IP)).andExpect(status().isOk());
        mockMvc.perform(from(CLIENT_IP)).andExpect(status().isTooManyRequests());
    }
    private static RateLimitProperties properties(
            boolean enabled, int qpsPerIp, int burstPerIp, int globalQps, int globalBurst) {
        return new RateLimitProperties(enabled, qpsPerIp, burstPerIp, globalQps, globalBurst, false, 10_000,
                Duration.ofMinutes(10), 1000);
    }

    private static MockMvc mockMvc(RateLimitProperties properties) {
        Clock clock = Clock.systemUTC();
        IpRateLimiter ipLimiter = new IpRateLimiter(properties, clock);
        GlobalRateLimiter globalLimiter = new GlobalRateLimiter(properties, clock);

        return MockMvcBuilders.standaloneSetup(new PingController())
                .addFilters(new RateLimitFilter(ipLimiter, globalLimiter, properties))
                .build();
    }

    private static MockHttpServletRequestBuilder from(String ip) {
        return get("/ping").with(request -> {
            request.setRemoteAddr(ip);
            return request;
        });
    }

    /** 被测过滤器后面的"正常业务"，只为验证放行与拦截。 */
    @RestController
    static class PingController {

        @GetMapping("/ping")
        Map<String, String> ping() {
            return Map.of("status", "pong");
        }
    }
}
