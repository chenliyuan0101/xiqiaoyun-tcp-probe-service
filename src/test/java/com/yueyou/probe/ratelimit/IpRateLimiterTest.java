package com.yueyou.probe.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.yueyou.probe.support.MutableClock;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 限流算法用例：不碰 HTTP、不碰真实时间（并发用例除外），全部毫秒级。
 */
@Tag("stub")
class IpRateLimiterTest {

    private static final String IP = "203.0.113.7";

    @Test
    void allowsBurstThenRejects() {
        IpRateLimiter limiter = limiter(10, 3, 100, clock());

        assertThat(limiter.tryAcquire(IP).allowed()).isTrue();
        assertThat(limiter.tryAcquire(IP).allowed()).isTrue();
        assertThat(limiter.tryAcquire(IP).allowed()).isTrue();

        Decision rejected = limiter.tryAcquire(IP);
        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.remaining()).isZero();
        assertThat(rejected.retryAfterSeconds()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void refillsTokensAsTimePasses() {
        MutableClock clock = clock();
        IpRateLimiter limiter = limiter(10, 3, 100, clock);

        for (int i = 0; i < 3; i++) {
            assertThat(limiter.tryAcquire(IP).allowed()).isTrue();
        }
        assertThat(limiter.tryAcquire(IP).allowed()).isFalse();

        clock.advance(Duration.ofMillis(100));      // 10 req/s → 100ms 补 1 个
        assertThat(limiter.tryAcquire(IP).allowed()).isTrue();
        assertThat(limiter.tryAcquire(IP).allowed()).isFalse();

        clock.advance(Duration.ofSeconds(10));      // 补到上限后被截断在 burst
        assertThat(limiter.tryAcquire(IP).allowed()).isTrue();
        assertThat(limiter.tryAcquire(IP).allowed()).isTrue();
        assertThat(limiter.tryAcquire(IP).allowed()).isTrue();
        assertThat(limiter.tryAcquire(IP).allowed()).isFalse();
    }

    @Test
    void retryAfterRoundsUpToWholeSeconds() {
        MutableClock clock = clock();
        IpRateLimiter limiter = limiter(1, 1, 100, clock);   // 1 req/s

        assertThat(limiter.tryAcquire(IP).allowed()).isTrue();
        clock.advance(Duration.ofMillis(300));               // 只有 0.3 个令牌

        Decision rejected = limiter.tryAcquire(IP);
        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.retryAfterSeconds()).as("缺 0.7 个令牌，向上取整为 1 秒").isEqualTo(1);
    }

    @Test
    void isolatesClientsByIp() {
        IpRateLimiter limiter = limiter(10, 2, 100, clock());

        assertThat(limiter.tryAcquire("10.0.0.1").allowed()).isTrue();
        assertThat(limiter.tryAcquire("10.0.0.1").allowed()).isTrue();
        assertThat(limiter.tryAcquire("10.0.0.1").allowed()).isFalse();

        assertThat(limiter.tryAcquire("10.0.0.2").allowed())
                .as("另一个 IP 不应受第一个 IP 影响")
                .isTrue();
    }

    @Test
    void evictsOnlyIdleBuckets() {
        MutableClock clock = clock();
        IpRateLimiter limiter = limiter(10, 2, 100, clock);

        limiter.tryAcquire(IP);
        limiter.tryAcquire(IP);

        clock.advance(Duration.ofSeconds(1));          // 桶已补满，但还在 TTL 内
        limiter.evictIdle();
        assertThat(limiter.trackedIps()).isEqualTo(1);

        clock.advance(Duration.ofMinutes(11));         // 超过 10 分钟空闲
        limiter.evictIdle();
        assertThat(limiter.trackedIps()).isZero();
    }

    @Test
    void rejectsNewIpsWhenCapacityReached() {
        IpRateLimiter limiter = limiter(10, 2, 2, clock());

        assertThat(limiter.tryAcquire("10.0.0.1").allowed()).isTrue();
        assertThat(limiter.tryAcquire("10.0.0.2").allowed()).isTrue();
        assertThat(limiter.trackedIps()).isEqualTo(2);

        Decision rejected = limiter.tryAcquire("10.0.0.3");
        assertThat(rejected.allowed()).as("达到容量上限后新 IP fail-closed").isFalse();
        assertThat(rejected.retryAfterSeconds()).isGreaterThanOrEqualTo(1);

        assertThat(limiter.tryAcquire("10.0.0.1").allowed())
                .as("已跟踪的 IP 不受容量上限影响")
                .isTrue();
    }

    @Test
    void doesNotOverIssueUnderConcurrency() throws Exception {
        // 这里必须用真实时钟：验证的是多线程下的原子性，不是时间逻辑
        IpRateLimiter limiter = new IpRateLimiter(1, 10, 100, Duration.ofMinutes(10), Clock.systemUTC());

        int threads = 10;
        int attemptsPerThread = 50;
        AtomicInteger allowed = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        List<Thread> workers = new ArrayList<>();

        long startedAt = System.nanoTime();
        for (int i = 0; i < threads; i++) {
            Thread worker = new Thread(() -> {
                try {
                    start.await();
                    for (int j = 0; j < attemptsPerThread; j++) {
                        if (limiter.tryAcquire(IP).allowed()) {
                            allowed.incrementAndGet();
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
            worker.start();
            workers.add(worker);
        }
        start.countDown();
        assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        long elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000L;

        // 允许数不能超过 burst + 这段时间补出来的令牌数（1 req/s，多给 1 个容错）
        long upperBound = 10 + elapsedMillis / 1000 + 1;
        assertThat((long) allowed.get())
                .as("并发下不能超发：allowed=%d, elapsed=%dms", allowed.get(), elapsedMillis)
                .isLessThanOrEqualTo(upperBound);
        assertThat(allowed.get()).isGreaterThan(0);
    }

    @Test
    void rejectsInvalidConfiguration() {
        Clock clock = Clock.systemUTC();
        assertThatThrownBy(() -> new IpRateLimiter(0, 0, 10, Duration.ofMinutes(1), clock))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new IpRateLimiter(10, 0, 10, Duration.ofMinutes(1), clock))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new IpRateLimiter(10, 20, 0, Duration.ofMinutes(1), clock))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static MutableClock clock() {
        return new MutableClock(Instant.parse("2026-11-27T10:00:00Z"));
    }

    private static IpRateLimiter limiter(int qps, int burst, int maxTrackedIps, Clock clock) {
        return new IpRateLimiter(qps, burst, maxTrackedIps, Duration.ofMinutes(10), clock);
    }
}
