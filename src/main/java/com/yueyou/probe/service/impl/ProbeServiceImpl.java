package com.yueyou.probe.service.impl;

import com.yueyou.probe.config.ProbeProperties;
import com.yueyou.probe.domain.ProbeResult;
import com.yueyou.probe.domain.ProbeTarget;

import com.yueyou.probe.service.ProbeService;
import com.yueyou.probe.service.ServerBusyException;
import com.yueyou.probe.service.TcpProbe;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * {@link ProbeService} 的实现：用 {@link Semaphore} 限制全局在途探测数。
 *
 * <p>为什么用信号量而不是线程池：
 * <ul>
 *   <li>线程池要靠"有界队列 + 拒绝策略"才等于限并发，默认的无界队列只是排队；</li>
 *   <li>信号量的 {@code tryAcquire(超时)} 可以让"排队"有明确上界：一有许可立刻拿到，等满就 503；</li>
 *   <li>排队时长与连接超时解耦：{@code timeout} 只算连接，排队时长单独写日志，{@code latencyMs} 仍然只反映连接本身。</li>
 * </ul>
 *
 * <p>为什么允许短暂排队：并发满往往只是瞬时抖动（几个慢目标同时占住许可），
 * 直接 503 会把可用容量浪费掉。排队上限默认 200ms（{@code probe.limits.max-wait-millis}），
 * 既吸收抖动，又不会把"快速失败"变成"请求堆积"。
 *
 * <p>为什么需要这层：IP 限流只管"频率"，管不住"同时在跑多少个"。
 * 5 个客户端各 10 QPS、单次探测耗时 8 秒，就是 400 个并发 socket。
 *
 * <p>许可数必须和"单次耗时"一起配平：吞吐上限 ≈ {@code maxInflight / p99 耗时}。
 */
@Service
@Slf4j
public class ProbeServiceImpl implements ProbeService {

    private final TcpProbe probe;
    private final ProbeProperties properties;
    private final int maxInflight;
    private final Semaphore inflight;

    /**
     * 构造器不能交给 {@code @RequiredArgsConstructor}：闸门的许可数要在构造时从配置取出来建
     * {@link Semaphore}，而 Lombok 只会生成字段赋值语句，无法承载"派生一个对象"这一步。
     *
     * <p>配置的合法性（{@code max-inflight > 0}）由 {@link ProbeProperties} 的紧凑构造器保证。
     */
    public ProbeServiceImpl(TcpProbe probe, ProbeProperties properties) {
        this.probe = Objects.requireNonNull(probe, "probe");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.maxInflight = properties.limits().maxInflight();
        // fair = true：探测是长任务，非公平模式下短请求会不断插队，长请求可能饿死
        this.inflight = new Semaphore(maxInflight, true);
    }

    @Override
    public ProbeResult probe(ProbeTarget target, Duration timeout) {
        int waitMillis = properties.limits().maxWaitMillis();
        long startedAt = System.nanoTime();

        boolean acquired;
        try {
            // fair=true + 定时获取：一有许可立刻拿到，不忙等、不惊群
            acquired = waitMillis <= 0
                    ? inflight.tryAcquire()
                    : inflight.tryAcquire(waitMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            // 中断来自批量请求的预算耗尽（future.cancel(true)）；还原标志，交给上层决定语义
            Thread.currentThread().interrupt();
            throw new ServerBusyException(maxInflight, elapsedMillis(startedAt), true);
        }

        if (!acquired) {
            long waitedMillis = waitMillis <= 0 ? 0 : elapsedMillis(startedAt);
            log.warn("rejected after queueing: waited {}ms (max-wait {}ms, max-inflight {})",
                    waitedMillis, waitMillis, maxInflight);
            throw new ServerBusyException(maxInflight, waitedMillis, false);
        }
        long waitedMillis = waitMillis <= 0 ? 0 : elapsedMillis(startedAt);
        if (waitedMillis > 0) {
            // 排队时长只进日志：调用方关心的是 latencyMs，排队的锅在本机不在目标
            log.debug("acquired permit after waiting {}ms", waitedMillis);
        }
        try {
            return probe.probe(target, timeout);
        } finally {
            // 必须在 finally：漏一次释放就永久少一个许可，跑久了服务会把自己锁死
            inflight.release();
        }
    }

    private static long elapsedMillis(long startedAtNanos) {
        return (System.nanoTime() - startedAtNanos) / 1_000_000L;
    }

    @Override
    public int availablePermits() {
        return inflight.availablePermits();
    }

    @Override
    public int maxInflight() {
        return maxInflight;
    }
}
