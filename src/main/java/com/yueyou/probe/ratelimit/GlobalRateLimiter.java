package com.yueyou.probe.ratelimit;

import com.yueyou.probe.config.RateLimitProperties;
import java.time.Clock;

import org.springframework.stereotype.Component;

/**
 * 全局 QPS 限流：整个服务共用**一个**令牌桶，用来兜住"多 IP 分布式刷"。
 *
 * <p>与 {@link IpRateLimiter} 的区别：不需要 {@code Map}（只有一个桶），因此也没有容量上限与回收问题；
 * 复用同一个 {@link TokenBucket} 算法，保证两层的补充/取整/`Retry-After` 语义完全一致。
 *
 * <p>判定顺序应当是"先 IP、后全局"：否则单个客户端刷满全局桶就能挡住所有其他客户端，
 * 等于把全局限流变成了放大器。
 *
 * <p>桶在构造时按配置建好——构造器因此手写（{@code @RequiredArgsConstructor} 只能生成字段赋值，
 * 无法派生对象），其余逻辑全是配置读取。
 */
@Component
public final class GlobalRateLimiter {

    private final Clock clock;
    private final TokenBucket bucket;

    public GlobalRateLimiter(RateLimitProperties properties, Clock clock) {
        this.clock = clock;
        this.bucket = new TokenBucket(properties.globalBurst(), properties.globalQps(), clock.millis());
    }

    /** 判断本次请求是否放行，并扣减全局令牌。 */
    public Decision tryAcquire() {
        return bucket.tryAcquire(clock.millis());
    }
}
