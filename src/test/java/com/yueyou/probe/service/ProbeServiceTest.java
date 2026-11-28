package com.yueyou.probe.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.yueyou.probe.domain.ProbeResult;
import com.yueyou.probe.domain.ProbeTarget;
import com.yueyou.probe.service.impl.ProbeBatchServiceImpl;
import com.yueyou.probe.service.impl.ProbeServiceImpl;
import com.yueyou.probe.support.TestProperties;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 并发闸门的用例：排队、拒绝、许可归还、中断。
 *
 * <p>用 {@link CountDownLatch} 精确控制"探测正在执行"的时刻，不依赖 sleep 的时序。
 */
@Tag("stub")
class ProbeServiceTest {

    private static final ProbeTarget TARGET = new ProbeTarget("127.0.0.1", 8080);
    private static final Duration TIMEOUT = Duration.ofSeconds(1);

    @Test
    void waitsForTheConfiguredBudgetThenRejects() throws Exception {
        CountDownLatch insideProbe = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        // 1 个许可 + 最多等 100ms
        ProbeService service = new ProbeServiceImpl(blockingProbe(insideProbe, release), TestProperties.probe(1, 100));
        Thread worker = startProbe(service);
        assertThat(insideProbe.await(5, TimeUnit.SECONDS)).isTrue();

        long startedAt = System.nanoTime();
        assertThatThrownBy(() -> service.probe(TARGET, TIMEOUT))
                .isInstanceOf(ServerBusyException.class)
                .hasMessageContaining("concurrent probes in flight")
                .satisfies(e -> {
                    ServerBusyException busy = (ServerBusyException) e;
                    assertThat(busy.interrupted()).isFalse();
                    assertThat(busy.waitedMillis()).isGreaterThanOrEqualTo(90L);
                });
        long elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000L;

        assertThat(elapsedMillis)
                .as("应该等满配置的 100ms 再拒绝，而不是立刻返回")
                .isGreaterThanOrEqualTo(90L);

        release.countDown();
        worker.join(5_000);
        assertThat(service.availablePermits()).isEqualTo(1);
    }

    @Test
    void succeedsWhenAPermitIsFreedWithinTheWaitBudget() throws Exception {
        CountDownLatch insideProbe = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        ProbeService service = new ProbeServiceImpl(blockingProbe(insideProbe, release), TestProperties.probe(1, 2_000));
        Thread worker = startProbe(service);
        assertThat(insideProbe.await(5, TimeUnit.SECONDS)).isTrue();

        // 80ms 后放行：排队中的第二个请求应该拿到许可并成功，而不是 503
        Thread releaser = new Thread(() -> {
            sleep(80);
            release.countDown();
        }, "permit-releaser");
        releaser.setDaemon(true);
        releaser.start();

        long startedAt = System.nanoTime();
        ProbeResult result = service.probe(TARGET, TIMEOUT);
        long elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000L;

        assertThat(result.connected()).isTrue();
        assertThat(elapsedMillis)
                .as("应该真的等到了许可（排队约 80ms 后成功），而不是立刻 503")
                .isGreaterThanOrEqualTo(50L);

        releaser.join(5_000);
        worker.join(5_000);
    }

    @Test
    void doesNotQueueWhenWaitBudgetIsZero() throws Exception {
        CountDownLatch insideProbe = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        ProbeService service = new ProbeServiceImpl(blockingProbe(insideProbe, release), TestProperties.probeNoWait(1));
        Thread worker = startProbe(service);
        assertThat(insideProbe.await(5, TimeUnit.SECONDS)).isTrue();

        long startedAt = System.nanoTime();
        assertThatThrownBy(() -> service.probe(TARGET, TIMEOUT)).isInstanceOf(ServerBusyException.class);
        long elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000L;

        assertThat(elapsedMillis)
                .as("max-wait-millis=0 时必须立即失败（保留改造前的语义）")
                .isLessThan(50L);

        release.countDown();
        worker.join(5_000);
    }

    @Test
    void restoresInterruptFlagWhenWaitingIsInterrupted() throws Exception {
        CountDownLatch insideProbe = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        ProbeService service = new ProbeServiceImpl(blockingProbe(insideProbe, release),
                TestProperties.probe(1, 5_000));
        Thread worker = startProbe(service);
        assertThat(insideProbe.await(5, TimeUnit.SECONDS)).isTrue();

        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> service.probe(TARGET, TIMEOUT))
                    .isInstanceOf(ServerBusyException.class)
                    .satisfies(e -> assertThat(((ServerBusyException) e).interrupted()).isTrue());
            assertThat(Thread.currentThread().isInterrupted())
                    .as("中断标志必须还原，不能被吞掉")
                    .isTrue();
        } finally {
            Thread.interrupted();   // 清掉，避免污染后续用例
            release.countDown();
            worker.join(5_000);
        }
    }

    @Test
    void allowsUpToMaxInflightConcurrently() throws Exception {
        CountDownLatch insideProbe = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);

        ProbeService service = new ProbeServiceImpl(blockingProbe(insideProbe, release), TestProperties.probeNoWait(2));
        Thread first = startProbe(service);
        Thread second = startProbe(service);

        assertThat(insideProbe.await(5, TimeUnit.SECONDS)).isTrue();
        assertThatThrownBy(() -> service.probe(TARGET, TIMEOUT)).isInstanceOf(ServerBusyException.class);

        release.countDown();
        first.join(5_000);
        second.join(5_000);
        assertThat(service.availablePermits()).isEqualTo(2);
    }

    @Test
    void releasesPermitWhenProbeThrows() {
        ProbeService service = new ProbeServiceImpl((target, timeout) -> {
            throw new IllegalStateException("boom");
        }, TestProperties.probe(2));

        assertThatThrownBy(() -> service.probe(TARGET, TIMEOUT)).isInstanceOf(IllegalStateException.class);
        assertThat(service.availablePermits())
                .as("异常路径也必须归还许可，否则服务会逐渐把自己锁死")
                .isEqualTo(2);
    }

    @Test
    void releasesPermitAfterSuccessfulProbe() {
        ProbeService service = new ProbeServiceImpl(
                (target, timeout) -> ProbeResult.connected(target, 1L, "127.0.0.1"), TestProperties.probe(3));

        List<ProbeResult> results = new CopyOnWriteArrayList<>();
        results.add(service.probe(TARGET, TIMEOUT));
        results.add(service.probe(TARGET, TIMEOUT));

        assertThat(results).hasSize(2).allMatch(ProbeResult::connected);
        assertThat(service.availablePermits()).isEqualTo(3);
    }

    @Test
    void rejectsInvalidMaxInflight() {
        assertThatThrownBy(() -> TestProperties.probe(0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-inflight");
    }

    @Test
    void rejectsNegativeWaitBudget() {
        assertThatThrownBy(() -> TestProperties.probe(64, -1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-wait-millis");
    }

    private static TcpProbe blockingProbe(CountDownLatch insideProbe, CountDownLatch release) {
        return (target, timeout) -> {
            insideProbe.countDown();
            await(release);
            return ProbeResult.connected(target, 1L, "127.0.0.1");
        };
    }

    private static Thread startProbe(ProbeService service) {
        Thread worker = new Thread(() -> service.probe(TARGET, TIMEOUT), "probe-holder");
        worker.setDaemon(true);
        worker.start();
        return worker;
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
