package com.yueyou.probe.ratelimit;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 按来源 IP 的令牌桶限流器，状态全部放在本机内存里（{@link ConcurrentHashMap}）。
 *
 * <p>三个并发要点：
 * <ul>
 *   <li><b>建桶原子</b>：用 {@code computeIfAbsent}，不用 {@code get + put}（后者并发下会互相覆盖、丢计数）；</li>
 *   <li><b>扣额度串行</b>：桶内 {@code synchronized}，锁粒度是单个 IP；</li>
 *   <li><b>容量兜底</b>：跟踪的 IP 数到上限后，新 IP 直接拒绝（fail-closed），保护内存不被扫描打爆。</li>
 * </ul>
 *
 * <p>时钟由外部注入：生产用系统时钟，测试用可推进的假时钟，避免用 {@code Thread.sleep} 测"恢复"。
 */
public final class IpRateLimiter {

    /** 每处理多少次请求触发一次空闲桶清理，避免为清理单独开线程。 */
    private static final int CLEAN_INTERVAL_REQUESTS = 1000;

    private final ConcurrentHashMap<String, TokenBucket> buckets = new ConcurrentHashMap<>();
    private final AtomicInteger requestsSinceCleanup = new AtomicInteger();

    private final int qpsPerIp;
    private final int burstPerIp;
    private final int maxTrackedIps;
    private final long idleTtlMillis;
    private final Clock clock;

    public IpRateLimiter(int qpsPerIp, int burstPerIp, int maxTrackedIps, Duration idleTtl, Clock clock) {
        if (qpsPerIp <= 0) {
            throw new IllegalArgumentException("qps-per-ip must be positive but was " + qpsPerIp);
        }
        if (burstPerIp <= 0) {
            throw new IllegalArgumentException("burst-per-ip must be positive but was " + burstPerIp);
        }
        if (maxTrackedIps <= 0) {
            throw new IllegalArgumentException("max-tracked-ips must be positive but was " + maxTrackedIps);
        }
        this.qpsPerIp = qpsPerIp;
        this.burstPerIp = burstPerIp;
        this.maxTrackedIps = maxTrackedIps;
        this.idleTtlMillis = idleTtl.toMillis();
        this.clock = clock;
    }

    /**
     * 判断该 IP 本次请求是否放行，并顺带扣减一个令牌。
     *
     * <p>注意：即使被拒绝，也不会为该 IP 新建桶之外的额外状态，调用方无需清理。
     */
    public Decision tryAcquire(String clientIp) {
        long now = clock.millis();
        maybeEvictIdle(now);

        TokenBucket bucket = buckets.computeIfAbsent(clientIp, ip -> {
            // 达到容量上限后不再跟踪新 IP：宁可拒绝新客户端，也不让 Map 无限增长
            if (buckets.size() >= maxTrackedIps) {
                return null;
            }
            return new TokenBucket(burstPerIp, qpsPerIp, now);
        });

        if (bucket == null) {
            return Decision.rejected(1);
        }
        return bucket.tryAcquire(now);
    }

    /** 当前跟踪的 IP 数量，用于观测与测试。 */
    public int trackedIps() {
        return buckets.size();
    }

    /** 立即清理空闲桶（测试用；生产由请求计数触发）。 */
    void evictIdle() {
        long now = clock.millis();
        buckets.entrySet().removeIf(entry -> entry.getValue().isIdle(now, idleTtlMillis));
    }

    private void maybeEvictIdle(long now) {
        if (requestsSinceCleanup.incrementAndGet() % CLEAN_INTERVAL_REQUESTS != 0) {
            return;
        }
        buckets.entrySet().removeIf(entry -> entry.getValue().isIdle(now, idleTtlMillis));
    }
}
