package com.yueyou.probe.dto;

import com.yueyou.probe.domain.ProbeResult;
import com.yueyou.probe.domain.ProbeStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * 批量探测响应。
 *
 * <p>字段设计原则：
 * <ul>
 *   <li><b>结果保序</b>：{@code results[i]} 严格对应请求里的 {@code targets[i]}；</li>
 *   <li><b>不重复计数</b>：目标总数就是 {@code results.size()}，不再单独给 {@code requested}；</li>
 *   <li><b>只给两个汇总值</b>：{@code connected}（连通数）与 {@code skipped}（未执行数）。
 *       前者用于"是否全部可达"，后者用于"有没有漏测"，其余状态看明细即可。</li>
 * </ul>
 *
 * @param connected  状态为 {@code CONNECTED} 的目标数
 * @param skipped    状态为 {@code SKIPPED}（预算耗尽 / 服务繁忙 / 中断）的目标数
 * @param durationMs 整个批次的耗时（毫秒）
 * @param results    每目标的完整结果，顺序与请求一致
 */
public record BatchProbeResponse(
        @Schema(description = "状态为 CONNECTED 的目标数", example = "1")
        int connected,

        @Schema(description = "未执行的目标数（预算耗尽 / 服务繁忙 / 中断）", example = "0")
        int skipped,

        @Schema(description = "整批耗时（毫秒）", example = "23")
        long durationMs,

        @Schema(description = "每个目标的结果，顺序与请求中的 targets 一一对应",
                example = """
                        [
                          {"host": "www.baidu.com", "port": 443, "status": "CONNECTED", "latencyMs": 13,
                           "resolvedIp": "36.152.44.132", "error": null},
                          {"host": "127.0.0.1", "port": 22, "status": "REFUSED", "latencyMs": 3,
                           "resolvedIp": "127.0.0.1", "error": "Connection refused: getsockopt"}
                        ]""")
        List<ProbeResponse> results) {

    public static BatchProbeResponse of(List<ProbeResult> results, long durationMs) {
        List<ProbeResponse> payload = results.stream().map(ProbeResponse::from).toList();
        int connected = count(results, ProbeStatus.CONNECTED);
        int skipped = count(results, ProbeStatus.SKIPPED);
        return new BatchProbeResponse(connected, skipped, durationMs, payload);
    }

    private static int count(List<ProbeResult> results, ProbeStatus status) {
        return (int) results.stream().filter(result -> result.status() == status).count();
    }
}
