package com.yueyou.probe.domain;

import java.util.Objects;

/**
 * 单个目标的一次探测结果。
 *
 * @param target      被探测的目标
 * @param status      结果状态；{@link ProbeStatus#CONNECTED} 表示握手成功
 * @param latencyMs   本次探测耗时（毫秒，含 DNS 解析与连接尝试）
 * @param resolvedIp  实际尝试连接的 IP；DNS 失败时为 {@code null}
 * @param error       失败原因的可读描述；成功时为 {@code null}
 */
public record ProbeResult(ProbeTarget target, ProbeStatus status, long latencyMs, String resolvedIp, String error) {

    public ProbeResult {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(status, "status");
        if (latencyMs < 0) {
            throw new IllegalArgumentException("latencyMs must not be negative but was " + latencyMs);
        }
    }

    public boolean connected() {
        return status == ProbeStatus.CONNECTED;
    }

    public static ProbeResult connected(ProbeTarget target, long latencyMs, String resolvedIp) {
        return new ProbeResult(target, ProbeStatus.CONNECTED, latencyMs, resolvedIp, null);
    }

    public static ProbeResult failed(ProbeTarget target, ProbeStatus status, long latencyMs, String resolvedIp, String error) {
        if (status == ProbeStatus.CONNECTED) {
            throw new IllegalArgumentException("failed() must not be used with CONNECTED");
        }
        return new ProbeResult(target, status, latencyMs, resolvedIp, error);
    }
}
