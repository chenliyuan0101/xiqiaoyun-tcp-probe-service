package com.yueyou.probe.controller;

import com.yueyou.probe.domain.ProbeResult;
import com.yueyou.probe.domain.ProbeTarget;
import com.yueyou.probe.dto.BatchProbeRequest;
import com.yueyou.probe.dto.BatchProbeResponse;
import com.yueyou.probe.dto.ProbeRequest;
import com.yueyou.probe.dto.ProbeResponse;
import com.yueyou.probe.service.ProbeBatchService;
import com.yueyou.probe.service.ProbeService;
import com.yueyou.probe.service.ProbeTimeouts;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 探测接口：单次与批量合在一个 Controller 里。
 *
 * <pre>
 * POST /api/v1/probe     {"host":"www.baidu.com","port":443,"timeoutMs":2000}
 * POST /api/v1/probes    {"targets":[{"host":"www.baidu.com","port":443}],"timeoutMs":2000,"concurrency":8}
 * </pre>
 *
 * <p>为什么合在一起：两个接口共用同一套依赖（超时规则、探测服务、目标校验），拆成两个 Controller
 * 会让构造器参数重复一遍，也让"同一个资源族"的路径分散在两个文件里。合起来后类名与路径前缀一致：
 * {@code /api/v1/probe} 是单数资源，{@code /api/v1/probes} 是集合。
 *
 * <p>Controller 只做三件事：绑定请求模型、把模型转成领域对象、把结果转成 DTO。
 * 校验（{@code ProbeTarget}）、超时（{@code ProbeTimeouts}）、并发（{@code ProbeService}）都不在这里实现。
 *
 * <p>状态码约定：
 * <ul>
 *   <li>探测不通 → {@code 200} + {@code status}（业务结果）；</li>
 *   <li>请求不合法 → {@code 400}（{@link ApiExceptionHandler}）；</li>
 *   <li>频率超限 → {@code 429}（{@code RateLimitFilter}）；在途数已满 → {@code 503}（{@link ProbeService}）。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1")
@Tag(name = "探测", description = "单次与批量 TCP 连通性探测")
public class ProbeController {

    private final ProbeService probeService;
    private final ProbeBatchService batchService;
    private final ProbeTimeouts timeouts;

    public ProbeController(ProbeService probeService, ProbeBatchService batchService, ProbeTimeouts timeouts) {
        this.probeService = probeService;
        this.batchService = batchService;
        this.timeouts = timeouts;
    }

    /** 单次探测：结果即该目标的状态。 */
    @Operation(summary = "单次探测",
            description = "对一个 host:port 做 TCP 连接探测。探测不通是正常业务结果（200 + status），不是 HTTP 错误。")
    @PostMapping("/probe")
    public ProbeResponse probe(@RequestBody ProbeRequest request) {
        ProbeTarget target = request.toTarget();
        ProbeResult result = probeService.probe(target, timeouts.resolve(request.timeoutMs()));
        return ProbeResponse.from(result);
    }

    /**
     * 批量探测：一次请求内并发探测全部目标，结果顺序与请求一致。
     *
     * <p>部分目标未执行（预算耗尽、服务繁忙）不会让整个请求失败，而是逐个标记 {@code SKIPPED}。
     */
    @Operation(summary = "批量探测",
            description = "一次请求并发探测多个目标，结果顺序与请求一致；未执行的目标标记为 SKIPPED。")
    @PostMapping("/probes")
    public BatchProbeResponse probeBatch(@RequestBody BatchProbeRequest request) {
        List<ProbeTarget> targets = toTargets(request);
        long startedAt = System.nanoTime();

        List<ProbeResult> results = batchService.probeAll(
                targets, timeouts.resolve(request.timeoutMs()), request.concurrency());

        long durationMs = (System.nanoTime() - startedAt) / 1_000_000L;
        return BatchProbeResponse.of(results, durationMs);
    }

    /** 逐个构造领域对象：非法目标在这里就失败（400），不会进入并发调度。 */
    private List<ProbeTarget> toTargets(BatchProbeRequest request) {
        if (request == null || request.targets() == null || request.targets().isEmpty()) {
            throw new IllegalArgumentException("targets must not be empty");
        }
        return request.targets().stream()
                .map(target -> {
                    if (target == null) {
                        throw new IllegalArgumentException("targets must not contain null elements");
                    }
                    return new ProbeTarget(target.host(), target.port());
                })
                .toList();
    }
}
