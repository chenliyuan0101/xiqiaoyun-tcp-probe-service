package com.yueyou.probe.service;

import com.yueyou.probe.service.TcpProbe;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.yueyou.probe.domain.ProbeResult;
import com.yueyou.probe.domain.ProbeTarget;
import com.yueyou.probe.support.TestProperties;
import com.yueyou.probe.service.impl.ProbeServiceImpl;
import com.yueyou.probe.service.impl.ProbeBatchServiceImpl;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 并发闸门用例：用可控阻塞的桩探针占住许可，验证"满了立即拒、失败也归还、恢复后继续放行"。
 */
@Tag("stub")
class ProbeServiceTest {

    private static final ProbeTarget TARGET = new ProbeTarget("127.0.0.1", 8080);
    private static final Duration TIMEOUT = Duration.ofSeconds(1);

    @Test
    void rejectsImmediatelyWhenAllPermitsAreInUse() throws Exception {
        CountDownLatch insideProbe = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        ProbeService service = new ProbeServiceImpl(blockingProbe(insideProbe, release), TestProperties.probe(1));
        Thread worker = startProbe(service);
        assertThat(insideProbe.await(5, TimeUnit.SECONDS)).isTrue();

        long startedAt = System.nanoTime();
        assertThatThrownBy(() -> service.probe(TARGET, TIMEOUT))
                .isInstanceOf(ServerBusyException.class)
                .hasMessageContaining("concurrent probes in flight");
        long elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000L;

        assertThat(elapsedMillis)
                .as("拿不到许可必须立即失败，不能排队（排队会吃掉调用方的时间预算）")
                .isLessThan(200);

        release.countDown();
        worker.join(5_000);
        assertThat(service.availablePermits()).isEqualTo(1);
    }

    @Test
    void allowsUpToMaxInflightConcurrently() throws Exception {
        CountDownLatch insideProbe = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);

        ProbeService service = new ProbeServiceImpl(blockingProbe(insideProbe, release), TestProperties.probe(2));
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
}
