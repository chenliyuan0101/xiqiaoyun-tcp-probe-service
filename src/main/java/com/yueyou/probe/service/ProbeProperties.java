package com.yueyou.probe.service;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 探测服务的执行侧配置，前缀 {@code probe}。
 *
 * <p>合并了原先的"超时"与"容量"两个配置类：它们同属"这个服务怎么执行探测"这一件事，
 * 拆成两个类会让 {@code ProbeService}、{@code ProbeBatchService}、{@code ProbeTimeouts}
 * 各注入一个，装配关系变复杂。现在统一一个 {@code probe} 前缀，限流配置（{@code probe.ratelimit}）
 * 仍单独一个类，因为它是一整块独立能力。
 *
 * <pre>
 * probe:
 *   default-timeout-ms: 2000
 *   max-timeout-ms: 10000
 *   limits:
 *     max-inflight: 64
 *     max-targets-per-request: 20
 *     default-concurrency: 8
 *     request-deadline: 10s
 * </pre>
 *
 * <p>校验都放在紧凑构造器里：配置写错时**启动即失败**，而不是等第一个请求才发现。
 *
 * @param defaultTimeoutMs 未传 timeoutMs 时使用的默认值
 * @param maxTimeoutMs     调用方可传的上限，超过会被截断
 * @param limits           执行容量：在途数、批量上限、批内并发、总预算
 */
@ConfigurationProperties(prefix = "probe")
public record ProbeProperties(
        @DefaultValue("2000") int defaultTimeoutMs,
        @DefaultValue("10000") int maxTimeoutMs,
        @DefaultValue Limits limits) {

    public ProbeProperties {
        if (defaultTimeoutMs <= 0) {
            throw new IllegalArgumentException("default-timeout-ms must be positive but was " + defaultTimeoutMs);
        }
        if (maxTimeoutMs < defaultTimeoutMs) {
            throw new IllegalArgumentException("max-timeout-ms (" + maxTimeoutMs
                    + ") must be >= default-timeout-ms (" + defaultTimeoutMs + ")");
        }
    }

    /**
     * 执行容量，对应 {@code probe.limits.*}。
     *
     * @param maxInflight          同时允许执行的探测数上限；吞吐 ≈ {@code maxInflight / p99 单次耗时}
     * @param maxTargetsPerRequest 单次批量请求允许的最大目标数
     * @param defaultConcurrency   批量未指定 concurrency 时的批内并发度
     * @param requestDeadline      批量请求总预算，超出后剩余目标标 {@code SKIPPED}
     */
    public record Limits(
            @DefaultValue("64") int maxInflight,
            @DefaultValue("20") int maxTargetsPerRequest,
            @DefaultValue("8") int defaultConcurrency,
            @DefaultValue("10s") Duration requestDeadline) {

        public Limits {
            if (maxInflight <= 0) {
                throw new IllegalArgumentException("max-inflight must be positive but was " + maxInflight);
            }
            if (maxTargetsPerRequest <= 0) {
                throw new IllegalArgumentException("max-targets-per-request must be positive but was "
                        + maxTargetsPerRequest);
            }
            if (defaultConcurrency <= 0) {
                throw new IllegalArgumentException("default-concurrency must be positive but was "
                        + defaultConcurrency);
            }
            if (requestDeadline.isNegative() || requestDeadline.isZero()) {
                throw new IllegalArgumentException("request-deadline must be positive but was " + requestDeadline);
            }
        }
    }
}
