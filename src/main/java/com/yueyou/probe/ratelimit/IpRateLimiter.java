package com.yueyou.probe.ratelimit;

import com.yueyou.probe.config.RateLimitProperties;
import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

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
 * <p>配置直接注入 {@link RateLimitProperties}，时钟由 {@code Clock} bean 注入（测试可换成假时钟）。
 * 参数合法性由配置 record 的紧凑构造器保证，本类不重复校验。
 */
@Component
@RequiredArgsConstructor
public final class IpRateLimiter {

    /** 每处理多少次请求触发一次空闲桶清理，避免为清理单独开线程。 */
    private static final int CLEAN_INTERVAL_REQUESTS = 1000;

    private final RateLimitProperties properties;
    private final Clock clock;

    private final ConcurrentHashMap<String, TokenBucket> buckets = new ConcurrentHashMap<>();
    private final AtomicInteger requestsSinceCleanup = new AtomicInteger();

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
            if (buckets.size() >= properties.maxTrackedIps()) {
                return null;
            }
            return new TokenBucket(properties.burstPerIp(), properties.qpsPerIp(), now);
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
        evictIdle(clock.millis());
    }

    private void maybeEvictIdle(long now) {
        if (requestsSinceCleanup.incrementAndGet() % CLEAN_INTERVAL_REQUESTS != 0) {
            return;
        }
        evictIdle(now);
    }

    private void evictIdle(long now) {
        long idleTtlMillis = properties.idleTtl().toMillis();
        buckets.entrySet().removeIf(entry -> entry.getValue().isIdle(now, idleTtlMillis));
    }
}
