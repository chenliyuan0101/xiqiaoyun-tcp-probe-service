package com.yueyou.probe.support;

import com.yueyou.probe.config.RateLimitProperties;
import com.yueyou.probe.config.ProbeProperties;
import java.time.Duration;

/**
 * 测试用的配置构造器。
 *
 * <p>服务类只接受 {@code ProbeProperties}，测试里如果每次都写
 * {@code new ProbeProperties(2000, 10_000, new Limits(64, 20, 8, Duration.ofSeconds(10)))} 会很啰嗦，
 * 这里给常用组合一个名字，让测试关注点保持在行为而不是参数上。
 */
public final class TestProperties {

    private TestProperties() {
    }

    /** 默认：超时 2000/10000、20 个目标上限、并发 8、预算 10 秒。 */
    public static ProbeProperties probe() {
        return probe(64);
    }

    /** 只改在途数，其余取默认（默认排队上限 200ms）。 */
    public static ProbeProperties probe(int maxInflight) {
        return probe(maxInflight, 200);
    }

    /** 指定在途数与排队上限；{@code maxWaitMillis = 0} 表示不排队（立即 503）。 */
    public static ProbeProperties probe(int maxInflight, int maxWaitMillis) {
        return new ProbeProperties(2000, 10_000,
                new ProbeProperties.Limits(maxInflight, maxWaitMillis, 20, 8, Duration.ofSeconds(10)),
                new ProbeProperties.Engine(1, 60_000));
    }

    /** 不排队：并发满时立刻 503（改造前的行为，用于验证旧语义没被破坏）。 */
    public static ProbeProperties probeNoWait(int maxInflight) {
        return probe(maxInflight, 0);
    }

    public static ProbeProperties probe(int maxInflight, int maxTargetsPerRequest, int defaultConcurrency,
                                        Duration requestDeadline) {
        return new ProbeProperties(2000, 10_000,
                new ProbeProperties.Limits(maxInflight, 200, maxTargetsPerRequest, defaultConcurrency, requestDeadline),
                new ProbeProperties.Engine(1, 60_000));
    }

    /** 只改超时，容量取默认。 */
    public static ProbeProperties probeTimeouts(int defaultTimeoutMs, int maxTimeoutMs) {
        return new ProbeProperties(defaultTimeoutMs, maxTimeoutMs,
                new ProbeProperties.Limits(64, 200, 20, 8, Duration.ofSeconds(10)),
                new ProbeProperties.Engine(1, 60_000));
    }

    /** 只关心 IP 维度时用：全局桶给默认值（200 / 400）。 */
    public static RateLimitProperties ipLimits(int qpsPerIp, int burstPerIp, int maxTrackedIps) {
        return new RateLimitProperties(true, qpsPerIp, burstPerIp, 200, 400, false, maxTrackedIps,
                Duration.ofMinutes(10), 1000);
    }

    /** 只关心全局维度时用。 */
    public static RateLimitProperties globalLimits(int globalQps, int globalBurst) {
        return new RateLimitProperties(true, 10, 20, globalQps, globalBurst, false, 10_000,
                Duration.ofMinutes(10), 1000);
    }
}
