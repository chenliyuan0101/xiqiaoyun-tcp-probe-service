package com.yueyou.probe.dto;

import com.yueyou.probe.domain.ProbeResult;
import com.yueyou.probe.domain.ProbeStatus;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 单次探测的对外响应。
 *
 * <p>字段刻意保持扁平且**无冗余**：能否连通只由 {@code status} 表达，不再额外给一个
 * {@code connected} 布尔值——两个字段表达同一件事时，一旦出现不一致（例如以后新增状态），
 * 调用方会不知道该信哪个。
 *
 * @param host       探测目标主机（已归一化）
 * @param port       探测目标端口
 * @param status     结果状态，7 种取值见 {@link ProbeStatus}
 * @param latencyMs  本次探测耗时（毫秒）；{@code SKIPPED} 时为 0
 * @param resolvedIp 实际尝试连接的 IP；DNS 失败或未执行时为 {@code null}
 * @param error      失败原因的可读描述；成功时为 {@code null}
 */
public record ProbeResponse(
        @Schema(description = "归一化后的目标主机（去空白、IPv6 去方括号）", example = "www.baidu.com")
        String host,

        @Schema(description = "目标端口", example = "443")
        int port,

        @Schema(description = "结果状态；判断是否连通只看它",
                example = "CONNECTED",
                allowableValues = {"CONNECTED", "REFUSED", "TIMEOUT", "UNREACHABLE",
                        "DNS_FAILURE", "INVALID_TARGET", "SKIPPED"})
        ProbeStatus status,

        @Schema(description = "本次探测耗时（毫秒，含 DNS 解析与连接尝试）；SKIPPED 时为 0", example = "16")
        long latencyMs,

        @Schema(description = "实际尝试连接的 IP；DNS 失败或未执行时为 null", example = "36.152.44.93")
        String resolvedIp,

        @Schema(description = "失败原因的可读描述；成功时为 null", example = "Connection refused: getsockopt")
        String error) {

    public static ProbeResponse from(ProbeResult result) {
        return new ProbeResponse(
                result.target().host(),
                result.target().port(),
                result.status(),
                result.latencyMs(),
                result.resolvedIp(),
                result.error());
    }
}
