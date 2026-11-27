package com.yueyou.probe.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.yueyou.probe.domain.ProbeResult;
import com.yueyou.probe.service.TcpProbe;
import java.time.Duration;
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

        mockMvc = MockMvcBuilders.standaloneSetup(new ProbeController(stubProbe, 2000, 10_000))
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
}
