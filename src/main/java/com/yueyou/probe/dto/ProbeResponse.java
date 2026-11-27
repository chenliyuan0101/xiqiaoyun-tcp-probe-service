package com.yueyou.probe.dto;

import com.yueyou.probe.domain.ProbeResult;
import com.yueyou.probe.domain.ProbeStatus;

/**
 * 单次探测的对外响应。
 *
 * <p>刻意做成扁平结构：调用方拿到的就是"哪个目标、通不通、多快、为什么不通"，
 * 不需要再解析嵌套。{@code connected} 是给"只想判断通不通"的调用方的便捷字段。
 */
public record ProbeResponse(
        String host,
        int port,
        ProbeStatus status,
        boolean connected,
        long latencyMs,
        String resolvedIp,
        String error) {

    public static ProbeResponse from(ProbeResult result) {
        return new ProbeResponse(
                result.target().host(),
                result.target().port(),
                result.status(),
                result.connected(),
                result.latencyMs(),
                result.resolvedIp(),
                result.error());
    }
}
