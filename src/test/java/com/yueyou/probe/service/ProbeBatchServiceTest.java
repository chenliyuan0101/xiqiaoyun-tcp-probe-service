package com.yueyou.probe.service;

import com.yueyou.probe.service.TcpProbe;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.yueyou.probe.domain.ProbeResult;
import com.yueyou.probe.domain.ProbeStatus;
import com.yueyou.probe.domain.ProbeTarget;
import com.yueyou.probe.support.TestProperties;
import com.yueyou.probe.service.impl.ProbeServiceImpl;
import com.yueyou.probe.service.impl.ProbeBatchServiceImpl;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 批量调度用例：结果保序、批内并发受限、总预算耗尽时标 SKIPPED、参数校验。
 */
@Tag("stub")
class ProbeBatchServiceTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(2);

    @Test
    void keepsResultsInRequestOrder() {
        // 故意让"越靠前的目标越慢"，如果实现是"谁先完成谁先返回"，顺序就会乱
        List<ProbeTarget> targets = List.of(
                new ProbeTarget("slow.example.com", 1),
                new ProbeTarget("mid.example.com", 2),
                new ProbeTarget("fast.example.com", 3));
        TcpProbe probe = (target, timeout) -> {
            sleep(target.port() == 1 ? 120 : target.port() == 2 ? 60 : 10);
            return ProbeResult.connected(target, target.port() * 10L, "127.0.0.1");
        };

        List<ProbeResult> results = batchService(probe, 20, 8, Duration.ofSeconds(5)).probeAll(targets, TIMEOUT, 3);

        assertThat(results).extracting(ProbeResult::target)
                .extracting(ProbeTarget::host)
                .containsExactly("slow.example.com", "mid.example.com", "fast.example.com");
    }

    @Test
    void limitsInBatchConcurrency() {
        AtomicInteger current = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        TcpProbe probe = (target, timeout) -> {
            peak.accumulateAndGet(current.incrementAndGet(), Math::max);
            try {
                sleep(40);
                return ProbeResult.connected(target, 1L, "127.0.0.1");
            } finally {
                current.decrementAndGet();
            }
        };
        List<ProbeTarget> targets = IntStream.rangeClosed(1, 8)
                .mapToObj(i -> new ProbeTarget("host" + i + ".example.com", i))
                .toList();

        List<ProbeResult> results = batchService(probe, 20, 8, Duration.ofSeconds(5)).probeAll(targets, TIMEOUT, 2);

        assertThat(results).hasSize(8).allMatch(ProbeResult::connected);
        assertThat(peak.get()).as("批内并发不应超过请求的 concurrency").isLessThanOrEqualTo(2);
    }

    @Test
    void marksSkippedWhenRequestBudgetIsExhausted() {
        TcpProbe slowProbe = (target, timeout) -> {
            sleep(400);
            return ProbeResult.connected(target, 400L, "127.0.0.1");
        };
        List<ProbeTarget> targets = List.of(
                new ProbeTarget("a.example.com", 1),
                new ProbeTarget("b.example.com", 2));

        // 总预算 100ms，单次探测要 400ms → 必须靠预算把整批压住
        ProbeBatchService service = batchService(slowProbe, 20, 2, Duration.ofMillis(100));
        long startedAt = System.nanoTime();
        List<ProbeResult> results = service.probeAll(targets, TIMEOUT, 2);
        long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L;

        assertThat(elapsedMs).as("整批必须在预算附近返回，而不是等单次超时").isLessThan(1_000);
        assertThat(results).hasSize(2).allMatch(result -> result.status() == ProbeStatus.SKIPPED);
        assertThat(results).allMatch(result -> result.error().contains("budget"));
    }

    @Test
    void marksSkippedWhenServerIsBusy() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch inside = new CountDownLatch(1);
        TcpProbe blocking = (target, timeout) -> {
            inside.countDown();
            awaitLatch(release);
            return ProbeResult.connected(target, 1L, "127.0.0.1");
        };
        // 全局只允许 1 个在途：先占住一个，批量里其余目标就只能 SKIPPED
        ProbeService probeService = new ProbeServiceImpl(blocking, TestProperties.probe(1));
        ProbeBatchService service = new ProbeBatchServiceImpl(probeService, TestProperties.probe(64, 20, 2, Duration.ofSeconds(5)));

        Thread holder = new Thread(() -> probeService.probe(new ProbeTarget("held.example.com", 1), TIMEOUT));
        holder.setDaemon(true);
        holder.start();
        assertThat(inside.await(5, TimeUnit.SECONDS)).isTrue();

        List<ProbeResult> results = service.probeAll(
                List.of(new ProbeTarget("x.example.com", 1), new ProbeTarget("y.example.com", 2)), TIMEOUT, 2);

        assertThat(results).hasSize(2).allMatch(result -> result.status() == ProbeStatus.SKIPPED);

        release.countDown();
        holder.join(5_000);
    }

    @Test
    void rejectsEmptyOrOversizedBatches() {
        ProbeBatchService service = batchService(
                (target, timeout) -> ProbeResult.connected(target, 1L, "127.0.0.1"), 2, 1, Duration.ofSeconds(1));

        assertThatThrownBy(() -> service.probeAll(List.of(), TIMEOUT, 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("empty");

        List<ProbeTarget> three = List.of(
                new ProbeTarget("a.example.com", 1),
                new ProbeTarget("b.example.com", 2),
                new ProbeTarget("c.example.com", 3));
        assertThatThrownBy(() -> service.probeAll(three, TIMEOUT, 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("too many targets");
    }

    private static ProbeBatchService batchService(
            TcpProbe probe, int maxTargets, int defaultConcurrency, Duration deadline) {
        return new ProbeBatchServiceImpl(
                new ProbeServiceImpl(probe, TestProperties.probe(64)),
                TestProperties.probe(64, maxTargets, defaultConcurrency, deadline));
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
