package com.yueyou.probe.service.impl;

import com.yueyou.probe.config.ProbeProperties;
import com.yueyou.probe.domain.ProbeResult;
import com.yueyou.probe.domain.ProbeStatus;
import com.yueyou.probe.domain.ProbeTarget;
import com.yueyou.probe.service.ProbeBatchService;
import com.yueyou.probe.service.ProbeService;
import com.yueyou.probe.service.ServerBusyException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * {@link ProbeBatchService} 的实现：虚拟线程并发 + 批内信号量 + 请求级预算。
 *
 * <p>三个约束，互相配合：
 * <ol>
 *   <li><b>批内并发</b>：用 {@link Semaphore} 限制同时执行的目标数，避免一次提交 20 个把所有许可抢光，
 *       影响其他请求；</li>
 *   <li><b>请求级预算</b>：整批必须在 {@code request-deadline} 内返回，超出预算的目标标
 *       {@link ProbeStatus#SKIPPED}，而不是让接口挂几十秒；</li>
 *   <li><b>结果保序</b>：返回顺序严格等于入参顺序，调用方按下标取值即可。</li>
 * </ol>
 *
 * <p>并发模型：Java 21 虚拟线程。探测是阻塞 IO（socket connect），虚拟线程不需要调线程池大小，
 * 真正的并发上限由这里的批内信号量和全局闸门（{@link ProbeService}）共同决定。
 *
 * <p>配置直接注入 {@link ProbeProperties}，合法性由其紧凑构造器保证，本类不重复校验。
 */
@Service
@RequiredArgsConstructor
public class ProbeBatchServiceImpl implements ProbeBatchService {

    private final ProbeService probeService;
    private final ProbeProperties properties;

    @Override
    public List<ProbeResult> probeAll(List<ProbeTarget> targets, Duration timeout, Integer concurrency) {
        int maxTargets = properties.limits().maxTargetsPerRequest();
        if (targets == null || targets.isEmpty()) {
            throw new IllegalArgumentException("targets must not be empty");
        }
        if (targets.size() > maxTargets) {
            throw new IllegalArgumentException("too many targets: " + targets.size() + ", at most " + maxTargets);
        }

        int effectiveConcurrency = resolveConcurrency(concurrency, targets.size());
        long deadlineNanos = System.nanoTime() + properties.limits().requestDeadline().toNanos();
        Semaphore batchGate = new Semaphore(effectiveConcurrency, true);

        List<ProbeResult> results = new ArrayList<>(targets.size());
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            List<Future<ProbeResult>> futures = new ArrayList<>(targets.size());
            for (ProbeTarget target : targets) {
                futures.add(executor.submit(() -> probeOne(target, timeout, batchGate, deadlineNanos)));
            }
            for (Future<ProbeResult> future : futures) {
                results.add(await(future, targets.get(results.size()), deadlineNanos));
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }

    private ProbeResult probeOne(ProbeTarget target, Duration timeout, Semaphore gate, long deadlineNanos) {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0) {
            return skipped(target, "request budget exhausted before start");
        }
        try {
            if (!gate.tryAcquire(remainingNanos, TimeUnit.NANOSECONDS)) {
                return skipped(target, "request budget exhausted while waiting for a slot");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return skipped(target, "interrupted while waiting for a slot");
        }

        try {
            long budgetNanos = Math.min(timeout.toNanos(), deadlineNanos - System.nanoTime());
            if (budgetNanos <= 0) {
                return skipped(target, "request budget exhausted before connect");
            }
            return probeService.probe(target, Duration.ofNanos(budgetNanos));
        } catch (ServerBusyException e) {
            // 全局闸门满了：这一条跳过，不能让整个批量请求失败
            return skipped(target, "server busy: in-flight limit reached");
        } finally {
            gate.release();
        }
    }

    /** 从 Future 取结果；到点还没完成就取消并标记跳过，保证整批在预算内返回。 */
    private ProbeResult await(Future<ProbeResult> future, ProbeTarget target, long deadlineNanos) {
        long remainingNanos = Math.max(1L, deadlineNanos - System.nanoTime());
        try {
            return future.get(remainingNanos, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            return skipped(target, "request budget exhausted before completion");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            return skipped(target, "interrupted while waiting for result");
        } catch (ExecutionException e) {
            return skipped(target, "probe failed: " + e.getCause());
        }
    }

    private static ProbeResult skipped(ProbeTarget target, String reason) {
        return ProbeResult.failed(target, ProbeStatus.SKIPPED, 0L, null, reason);
    }

    private int resolveConcurrency(Integer requested, int targetCount) {
        int desired = requested == null ? properties.limits().defaultConcurrency() : requested;
        if (desired <= 0) {
            throw new IllegalArgumentException("concurrency must be positive but was " + desired);
        }
        return Math.min(desired, Math.min(targetCount, properties.limits().maxTargetsPerRequest()));
    }
}
