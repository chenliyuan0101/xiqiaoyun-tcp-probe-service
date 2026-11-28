package com.yueyou.probe.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.yueyou.probe.support.MutableClock;
import com.yueyou.probe.support.TestProperties;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 全局 QPS 限流用例：只有一个桶，不涉及 IP 维度。
 */
@Tag("stub")
class GlobalRateLimiterTest {

    @Test
    void allowsBurstThenRejects() {
        GlobalRateLimiter limiter = new GlobalRateLimiter(TestProperties.globalLimits(10, 3), clock());

        assertThat(limiter.tryAcquire().allowed()).isTrue();
        assertThat(limiter.tryAcquire().allowed()).isTrue();
        assertThat(limiter.tryAcquire().allowed()).isTrue();

        Decision rejected = limiter.tryAcquire();
        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.retryAfterSeconds()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void refillsTokensAsTimePasses() {
        MutableClock clock = clock();
        GlobalRateLimiter limiter = new GlobalRateLimiter(TestProperties.globalLimits(10, 2), clock);

        assertThat(limiter.tryAcquire().allowed()).isTrue();
        assertThat(limiter.tryAcquire().allowed()).isTrue();
        assertThat(limiter.tryAcquire().allowed()).isFalse();

        clock.advance(Duration.ofMillis(100));      // 10/s → 100ms 补 1 个
        assertThat(limiter.tryAcquire().allowed()).isTrue();
        assertThat(limiter.tryAcquire().allowed()).isFalse();
    }

    @Test
    void retryAfterRoundsUpToWholeSeconds() {
        MutableClock clock = clock();
        GlobalRateLimiter limiter = new GlobalRateLimiter(TestProperties.globalLimits(1, 1), clock);

        assertThat(limiter.tryAcquire().allowed()).isTrue();
        clock.advance(Duration.ofMillis(300));

        Decision rejected = limiter.tryAcquire();
        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.retryAfterSeconds()).isEqualTo(1);
    }

    @Test
    void rejectsInvalidConfiguration() {
        Clock clock = Clock.systemUTC();
        assertThatThrownBy(() -> TestProperties.globalLimits(0, 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TestProperties.globalLimits(10, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static MutableClock clock() {
        return new MutableClock(Instant.parse("2026-11-27T10:00:00Z"));
    }
}
