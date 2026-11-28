package com.yueyou.probe.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.yueyou.probe.domain.ProbeResult;
import com.yueyou.probe.domain.ProbeTarget;
import com.yueyou.probe.service.ProbeBatchService;
import com.yueyou.probe.service.ProbeService;
import com.yueyou.probe.service.impl.ProbeBatchServiceImpl;
import com.yueyou.probe.service.impl.ProbeServiceImpl;
import com.yueyou.probe.service.ProbeTimeouts;
import com.yueyou.probe.service.TcpProbe;
import com.yueyou.probe.support.TestProperties;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * Controller 的虚拟测试，只负责两件在 HTTP 端到端用例里**验证不了**的事：
 *
 * <ol>
 *   <li>JSON 字段级契约（6 个字段一一核对）；</li>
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

        ProbeService service = new ProbeServiceImpl(stubProbe, TestProperties.probe(64));
        ProbeBatchService batchService = new ProbeBatchServiceImpl(service, TestProperties.probe(64, 20, 8, Duration.ofSeconds(5)));
        mockMvc = MockMvcBuilders
                .standaloneSetup(new ProbeController(service, batchService, new ProbeTimeouts(TestProperties.probe())))
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    @Test
    void returnsCompleteJsonContract() throws Exception {
        mockMvc.perform(json("{\"host\":\"www.baidu.com\",\"port\":443}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.host").value("www.baidu.com"))
                .andExpect(jsonPath("$.port").value(443))
                .andExpect(jsonPath("$.status").value("CONNECTED"))
                .andExpect(jsonPath("$.latencyMs").value(12))
                .andExpect(jsonPath("$.resolvedIp").value("93.184.216.34"))
                .andExpect(jsonPath("$.error").isEmpty());
    }

    @Test
    void usesDefaultTimeoutWhenOmitted() throws Exception {
        mockMvc.perform(json("{\"host\":\"www.baidu.com\",\"port\":443}"))
                .andExpect(status().isOk());

        assertThat(receivedTimeout.get()).isEqualTo(Duration.ofMillis(2000));
    }

    @Test
    void clampsTimeoutToConfiguredMaximum() throws Exception {
        mockMvc.perform(json("{\"host\":\"www.baidu.com\",\"port\":443,\"timeoutMs\":60000}"))
                .andExpect(status().isOk());

        assertThat(receivedTimeout.get()).isEqualTo(Duration.ofMillis(10_000));
    }

    @Test
    void rejectsNonPositiveTimeout() throws Exception {
        mockMvc.perform(json("{\"host\":\"www.baidu.com\",\"port\":443,\"timeoutMs\":0}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void rejectsMalformedJson() throws Exception {
        mockMvc.perform(json("{not-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail", containsString("malformed JSON")));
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

        ProbeService busyService = new ProbeServiceImpl(blocking, TestProperties.probeNoWait(1));
        ProbeBatchService busyBatchService = new ProbeBatchServiceImpl(busyService, TestProperties.probe(64, 20, 8, Duration.ofSeconds(5)));
        MockMvc busyMockMvc = MockMvcBuilders
                .standaloneSetup(new ProbeController(busyService, busyBatchService, new ProbeTimeouts(TestProperties.probe())))
                .setControllerAdvice(new ApiExceptionHandler())
                .build();

        Thread holder = new Thread(
                () -> busyService.probe(new ProbeTarget("127.0.0.1", 1), Duration.ofSeconds(1)), "probe-holder");
        holder.setDaemon(true);
        holder.start();
        assertThat(insideProbe.await(5, TimeUnit.SECONDS)).isTrue();

        busyMockMvc.perform(json("{\"host\":\"127.0.0.1\",\"port\":1}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(content().string(containsString("server busy")));

        release.countDown();
        holder.join(5_000);
    }

    private static MockHttpServletRequestBuilder json(String body) {
        return post("/api/v1/probe").contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
