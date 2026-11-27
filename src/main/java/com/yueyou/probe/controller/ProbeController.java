package com.yueyou.probe.controller;

import com.yueyou.probe.domain.ProbeResult;
import com.yueyou.probe.domain.ProbeTarget;
import com.yueyou.probe.dto.ProbeResponse;
import com.yueyou.probe.service.ProbeService;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 单次 TCP 探测接口。
 *
 * <pre>
 * GET /api/v1/probe?host=www.baidu.com&amp;port=443&amp;timeoutMs=2000
 * </pre>
 *
 * <p>设计约定：
 * <ul>
 *   <li>"探测不通"是正常结果，返回 {@code 200} + {@code status}，不是错误码；</li>
 *   <li>请求本身不合法 → {@code 400}（由 {@link ApiExceptionHandler} 统一转换）；</li>
 *   <li>频率超限 → {@code 429}（Filter 层）；服务并发已满 → {@code 503}（{@link ProbeService}）；</li>
 *   <li>目标校验复用领域对象 {@link ProbeTarget}，Controller 不重复写一套规则。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/probe")
public class ProbeController {

    private final ProbeService probeService;
    private final int defaultTimeoutMs;
    private final int maxTimeoutMs;

    public ProbeController(ProbeService probeService,
                           @Value("${probe.default-timeout-ms:2000}") int defaultTimeoutMs,
                           @Value("${probe.max-timeout-ms:10000}") int maxTimeoutMs) {
        this.probeService = probeService;
        this.defaultTimeoutMs = defaultTimeoutMs;
        this.maxTimeoutMs = maxTimeoutMs;
    }

    @GetMapping
    public ProbeResponse probe(@RequestParam String host,
                               @RequestParam int port,
                               @RequestParam(required = false) Integer timeoutMs) {
        ProbeTarget target = new ProbeTarget(host, port);
        ProbeResult result = probeService.probe(target, Duration.ofMillis(resolveTimeout(timeoutMs)));
        return ProbeResponse.from(result);
    }

    /** 未传用默认值；超过服务端上限则截断（而不是报错），保证接口不会被一次请求占住太久。 */
    private int resolveTimeout(Integer requestedTimeoutMs) {
        if (requestedTimeoutMs == null) {
            return defaultTimeoutMs;
        }
        if (requestedTimeoutMs <= 0) {
            throw new IllegalArgumentException("timeoutMs must be positive but was " + requestedTimeoutMs);
        }
        return Math.min(requestedTimeoutMs, maxTimeoutMs);
    }
}
