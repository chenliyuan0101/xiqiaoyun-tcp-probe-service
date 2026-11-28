package com.yueyou.probe.service;

import com.yueyou.probe.domain.ProbeResult;
import com.yueyou.probe.domain.ProbeStatus;
import com.yueyou.probe.domain.ProbeTarget;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 批量探测：一次请求内并发探测多个目标。
 *
 * <p>三个约束，互相配合：
 * <ol>
 *   <li><b>批内并发</b>：用 {@link Semaphore} 限制同时执行的目标数，避免一次提交 20 个把所有许可抢光，
 *       影响其他请求；</li>
 *   <li><b>请求级预算</b>：整批必须在 {@code requestDeadline} 内返回，超出预算的目标标
 *       {@link ProbeStatus#SKIPPED}，而不是让接口挂几十秒；</li>
 *   <li><b>结果保序</b>：返回顺序严格等于入参顺序，调用方按下标取值即可。</li>
 * </ol>
 *
 * <p>并发模型：Java 21 虚拟线程。探测是阻塞 IO（socket connect），虚拟线程不需要调线程池大小，
 * 真正的并发上限由这里的 {@code Semaphore} 和全局闸门（{@link ProbeService}）共同决定。
 */
public class ProbeBatchService {

    private final ProbeService probeService;
    private final int maxTargetsPerRequest;
    private final int defaultConcurrency;
    private final Duration requestDeadline;

    public ProbeBatchService(ProbeService probeService, int maxTargetsPerRequest, int defaultConcurrency,
                             Duration requestDeadline) {
        if (maxTargetsPerRequest <= 0) {
            throw new IllegalArgumentException("max-targets-per-request must be positive");
        }
        if (defaultConcurrency <= 0) {
            throw new IllegalArgumentException("default-concurrency must be positive");
        }
        if (requestDeadline.isNegative() || requestDeadline.isZero()) {
            throw new IllegalArgumentException("request-deadline must be positive");
        }
        this.probeService = Objects.requireNonNull(probeService, "probeService");
        this.maxTargetsPerRequest = maxTargetsPerRequest;
        this.defaultConcurrency = defaultConcurrency;
        this.requestDeadline = requestDeadline;
    }

    /**
     * 并发探测一批目标。
     *
     * @param targets     目标列表（按顺序返回结果）
     * @param timeout     单个目标的连接超时
     * @param concurrency 批内并发度，{@code null} 用默认值；超过目标数时自动收敛
     * @return 与 {@code targets} 同序的结果；永不返回 {@code null} 元素
     * @throws IllegalArgumentException 目标数为空或超过上限
     */
    public List<ProbeResult> probeAll(List<ProbeTarget> targets, Duration timeout, Integer concurrency) {
        if (targets == null || targets.isEmpty()) {
            throw new IllegalArgumentException("targets must not be empty");
        }
        if (targets.size() > maxTargetsPerRequest) {
            throw new IllegalArgumentException(
                    "too many targets: " + targets.size() + ", at most " + maxTargetsPerRequest);
        }
        Objects.requireNonNull(timeout, "timeout");

        int effectiveConcurrency = resolveConcurrency(concurrency, targets.size());
        long deadlineNanos = System.nanoTime() + requestDeadline.toNanos();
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
        int desired = requested == null ? defaultConcurrency : requested;
        if (desired <= 0) {
            throw new IllegalArgumentException("concurrency must be positive but was " + desired);
        }
        return Math.min(desired, Math.min(targetCount, maxTargetsPerRequest));
    }
}
