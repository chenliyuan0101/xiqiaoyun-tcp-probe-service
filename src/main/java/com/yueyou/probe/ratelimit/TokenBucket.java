package com.yueyou.probe.ratelimit;

/**
 * 单个客户端（IP）的令牌桶。
 *
 * <p>只有两个字段需要维护，补充是"惰性"的：请求到来时按经过的时间补令牌，不依赖定时器。
 *
 * <p>并发：{@code synchronized} 锁的是**单个桶**。同一 IP 的并发请求本来就该串行扣额度，
 * 不同 IP 走不同桶、无竞争，因此不需要更复杂的无锁结构。
 */
final class TokenBucket {

    private final int capacity;
    private final double refillPerMilli;

    private double tokens;
    private long lastRefillMillis;
    private long lastAccessMillis;

    TokenBucket(int capacity, int qps, long nowMillis) {
        this.capacity = capacity;
        this.refillPerMilli = qps / 1000.0;
        this.tokens = capacity;
        this.lastRefillMillis = nowMillis;
        this.lastAccessMillis = nowMillis;
    }

    synchronized Decision tryAcquire(long nowMillis) {
        refill(nowMillis);
        lastAccessMillis = Math.max(lastAccessMillis, nowMillis);

        if (tokens >= 1.0) {
            tokens -= 1.0;
            return Decision.allowed((int) tokens);
        }

        long waitMillis = (long) Math.ceil((1.0 - tokens) / refillPerMilli);
        long waitSeconds = Math.max(1L, (waitMillis + 999L) / 1000L);
        return Decision.rejected(waitSeconds);
    }

    /**
     * 只有"满桶"且长时间没人访问才算空闲：正在恢复的桶不能被删，否则额度会被重置。
     *
     * <p>必须先补充再判断——补充是惰性的，若长时间无请求，{@code tokens} 会停在旧值，
     * 直接判断会导致这种桶永远不被回收。
     */
    synchronized boolean isIdle(long nowMillis, long idleTtlMillis) {
        refill(nowMillis);
        return tokens >= capacity && nowMillis - lastAccessMillis > idleTtlMillis;
    }

    private void refill(long nowMillis) {
        long elapsed = nowMillis - lastRefillMillis;
        if (elapsed > 0) {
            // 系统校时回拨时 elapsed 为负，直接跳过补充，避免令牌凭空增加或长期不补充
            tokens = Math.min(capacity, tokens + elapsed * refillPerMilli);
            lastRefillMillis = nowMillis;
        }
    }
}
