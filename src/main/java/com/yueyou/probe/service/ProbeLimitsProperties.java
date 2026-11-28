package com.yueyou.probe.service;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 探测执行侧的容量配置，前缀 {@code probe.limits}。
 *
 * @param maxInflight           同时允许执行的探测数上限；吞吐 ≈ {@code maxInflight / p99 单次耗时}
 * @param maxTargetsPerRequest  单次批量请求允许的最大目标数
 * @param defaultConcurrency    批量请求未指定 concurrency 时的批内并发度
 * @param requestDeadline       批量请求的总预算，超出后剩余目标标 {@code SKIPPED}
 */
@ConfigurationProperties(prefix = "probe.limits")
public record ProbeLimitsProperties(
        @DefaultValue("64") int maxInflight,
        @DefaultValue("20") int maxTargetsPerRequest,
        @DefaultValue("8") int defaultConcurrency,
        @DefaultValue("10s") Duration requestDeadline) {
}
