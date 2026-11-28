package com.yueyou.probe.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.yueyou.probe.domain.ProbeResult;
import com.yueyou.probe.service.ProbeBatchService;
import com.yueyou.probe.service.ProbeService;
import com.yueyou.probe.service.impl.ProbeBatchServiceImpl;
import com.yueyou.probe.service.impl.ProbeServiceImpl;
import com.yueyou.probe.service.ProbeTimeouts;
import com.yueyou.probe.service.TcpProbe;
import com.yueyou.probe.support.TestProperties;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * 批量接口的 Web 契约用例：请求体解析、结果保序、汇总字段、非法输入。
 */
@Tag("stub")
class ProbeControllerBatchContractTest {

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        // 端口号决定"延迟"与"是否连通"，方便断言顺序与计数
        TcpProbe probe = (target, timeout) -> target.port() == 9999
                ? ProbeResult.failed(target, com.yueyou.probe.domain.ProbeStatus.REFUSED, 1L, "127.0.0.1", "refused")
                : ProbeResult.connected(target, target.port() * 10L, "127.0.0.1");
        ProbeService probeService = new ProbeServiceImpl(probe, TestProperties.probe(64));
        ProbeBatchService batchService = new ProbeBatchServiceImpl(probeService, TestProperties.probe(64, 20, 8, Duration.ofSeconds(5)));

        mockMvc = MockMvcBuilders
                .standaloneSetup(new ProbeController(probeService, batchService, new ProbeTimeouts(TestProperties.probe())))
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    @Test
    void returnsResultsInRequestOrderWithSummary() throws Exception {
        String body = """
                {"targets":[
                  {"host":"first.example.com","port":443},
                  {"host":"second.example.com","port":9999},
                  {"host":"third.example.com","port":80}
                ]}""";

        mockMvc.perform(post("/api/v1/probes").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.skipped").value(0))
                .andExpect(jsonPath("$.connected").value(2))
                .andExpect(jsonPath("$.results[0].host").value("first.example.com"))
                .andExpect(jsonPath("$.results[0].status").value("CONNECTED"))
                .andExpect(jsonPath("$.results[1].host").value("second.example.com"))
                .andExpect(jsonPath("$.results[1].status").value("REFUSED"))
                .andExpect(jsonPath("$.results[2].host").value("third.example.com"))
                .andExpect(jsonPath("$.results[2].status").value("CONNECTED"));
    }

    @Test
    void rejectsEmptyTargets() throws Exception {
        mockMvc.perform(post("/api/v1/probes").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targets\":[]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail", containsString("targets")));
    }

    @Test
    void rejectsIllegalPortInBatch() throws Exception {
        mockMvc.perform(post("/api/v1/probes").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targets\":[{\"host\":\"a.example.com\",\"port\":70000}]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail", containsString("port")));
    }

    @Test
    void rejectsIllegalHostCharactersInBatch() throws Exception {
        mockMvc.perform(post("/api/v1/probes").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targets\":[{\"host\":\"a.com; rm -rf /\",\"port\":80}]}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void rejectsNonPositiveTimeout() throws Exception {
        mockMvc.perform(post("/api/v1/probes").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targets\":[{\"host\":\"a.example.com\",\"port\":80}],\"timeoutMs\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail", containsString("timeoutMs")));
    }

    @Test
    void appliesDefaultTimeoutWhenOmitted() throws Exception {
        // 默认超时生效的间接证据：请求成功返回，且结果里没有因超时产生的失败
        String body = "{\"targets\":[{\"host\":\"a.example.com\",\"port\":80}]}";

        String response = mockMvc.perform(post("/api/v1/probes").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(response).contains("\"status\":\"CONNECTED\"");
    }

    /** 请求体不是合法 JSON 时也要返回 problem+json，而不是 Spring 默认错误页。 */
    @Test
    void returnsProblemDetailForMalformedJson() throws Exception {
        mockMvc.perform(post("/api/v1/probes").contentType(MediaType.APPLICATION_JSON).content("{not-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.title").value("Bad Request"))
                .andExpect(jsonPath("$.detail", containsString("malformed JSON")));
    }
}
