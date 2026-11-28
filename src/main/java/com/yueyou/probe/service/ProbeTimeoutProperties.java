package com.yueyou.probe.service;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 超时相关的配置，前缀 {@code probe}（与 {@code probe.limits} / {@code probe.ratelimit} 同级）。
 *
 * @param defaultTimeoutMs 未传 timeoutMs 时使用的默认值
 * @param maxTimeoutMs     调用方可传的上限，超过会被截断
 */
@ConfigurationProperties(prefix = "probe")
public record ProbeTimeoutProperties(
        @DefaultValue("2000") int defaultTimeoutMs,
        @DefaultValue("10000") int maxTimeoutMs) {
}
