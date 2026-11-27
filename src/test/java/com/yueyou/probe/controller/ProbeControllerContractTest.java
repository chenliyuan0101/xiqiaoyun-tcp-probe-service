package com.yueyou.probe.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.yueyou.probe.domain.ProbeResult;
import com.yueyou.probe.domain.ProbeTarget;
import com.yueyou.probe.service.ProbeService;
import com.yueyou.probe.service.TcpProbe;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * Controller 的虚拟测试，只负责两件在 HTTP 端到端用例里**验证不了**的事：
 *
 * <ol>
 *   <li>JSON 字段级契约（七个字段一一核对）；</li>
 *   <li>超时参数的默认值与上限截断——需要拿到真实传给引擎的 {@link Duration}，只能靠桩探针捕获。</li>
 * </ol>
 *
 * <p>状态码与参数校验由 {@link ProbeHttpEndToEndTest} 打真实端口覆盖，这里不再重复。
 */
@Tag("stub")
class ProbeControllerContractTest {

    private final AtomicReference<Duration> receivedTimeout = new AtomicReference<>();

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        TcpProbe stubProbe = (target, timeout) -> {
            receivedTimeout.set(timeout);
            return ProbeResult.connected(target, 12L, "93.184.216.34");
        };

        ProbeService service = new ProbeService(stubProbe, 64);
        mockMvc = MockMvcBuilders.standaloneSetup(new ProbeController(service, 2000, 10_000))
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    @Test
    void returnsCompleteJsonContract() throws Exception {
        mockMvc.perform(get("/api/v1/probe").param("host", "www.baidu.com").param("port", "443"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.host").value("www.baidu.com"))
                .andExpect(jsonPath("$.port").value(443))
                .andExpect(jsonPath("$.status").value("CONNECTED"))
                .andExpect(jsonPath("$.connected").value(true))
                .andExpect(jsonPath("$.latencyMs").value(12))
                .andExpect(jsonPath("$.resolvedIp").value("93.184.216.34"))
                .andExpect(jsonPath("$.error").isEmpty());
    }

    @Test
    void usesDefaultTimeoutWhenOmitted() throws Exception {
        mockMvc.perform(get("/api/v1/probe").param("host", "www.baidu.com").param("port", "443"))
                .andExpect(status().isOk());

        assertThat(receivedTimeout.get()).isEqualTo(Duration.ofMillis(2000));
    }

    @Test
    void clampsTimeoutToConfiguredMaximum() throws Exception {
        mockMvc.perform(get("/api/v1/probe")
                        .param("host", "www.baidu.com").param("port", "443").param("timeoutMs", "60000"))
                .andExpect(status().isOk());

        assertThat(receivedTimeout.get()).isEqualTo(Duration.ofMillis(10_000));
    }

    @Test
    void rejectsNonPositiveTimeout() throws Exception {
        mockMvc.perform(get("/api/v1/probe")
                        .param("host", "www.baidu.com").param("port", "443").param("timeoutMs", "0"))
                .andExpect(status().isBadRequest());
    }

    /** 并发已满：必须返回 503 + Retry-After，而不是 500 或长时间挂住。 */
    @Test
    void returns503WithRetryAfterWhenServerIsBusy() throws Exception {
        CountDownLatch insideProbe = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        TcpProbe blocking = (target, timeout) -> {
            insideProbe.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ProbeResult.connected(target, 1L, "127.0.0.1");
        };

        ProbeService busyService = new ProbeService(blocking, 1);
        MockMvc busyMockMvc = MockMvcBuilders
                .standaloneSetup(new ProbeController(busyService, 2000, 10_000))
                .setControllerAdvice(new ApiExceptionHandler())
                .build();

        Thread holder = new Thread(
                () -> busyService.probe(new ProbeTarget("127.0.0.1", 1), Duration.ofSeconds(1)), "probe-holder");
        holder.setDaemon(true);
        holder.start();
        assertThat(insideProbe.await(5, TimeUnit.SECONDS)).isTrue();

        busyMockMvc.perform(get("/api/v1/probe").param("host", "127.0.0.1").param("port", "1"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(content().string(containsString("server busy")));

        release.countDown();
        holder.join(5_000);
    }
}
