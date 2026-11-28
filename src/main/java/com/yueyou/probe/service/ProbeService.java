package com.yueyou.probe.service;

import com.yueyou.probe.domain.ProbeResult;
import com.yueyou.probe.domain.ProbeTarget;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import org.springframework.stereotype.Service;

/**
 * 探测服务：在真正的探测动作外面加一层**全局在途数**闸门。
 *
 * <p>为什么需要这层：IP 限流只管"频率"，管不住"同时在跑多少个"。
 * 5 个客户端各 10 QPS、单次探测耗时 8 秒，就是 400 个并发 socket——限流一个都没拦，
 * 但 fd 和内存已经爆了（平均并发 = 到达速率 × 耗时）。
 *
 * <p>为什么用 {@link Semaphore} 而不是线程池：
 * <ul>
 *   <li>线程池要靠"有界队列 + 拒绝策略"才等于限并发，默认的无界队列只是排队；</li>
 *   <li>排队会消耗调用方的时间预算（排 3 秒再连 2 秒 = 等了 5 秒），而且 {@code latencyMs} 会失真；</li>
 *   <li>{@code tryAcquire()} 立即判定，能明确返回 503，语义干净。</li>
 * </ul>
 *
 * <p>许可数必须和"单次耗时"一起配平：吞吐上限 ≈ {@code maxInflight / p99 耗时}。
 */
@Service
public class ProbeService {

    private final TcpProbe probe;
    private final int maxInflight;
    private final Semaphore inflight;

    /**
     * 构造器不能交给 {@code @RequiredArgsConstructor}：闸门的许可数要在构造时从配置取出来建 {@link Semaphore}，
     * 而 Lombok 只会生成字段赋值语句，无法承载"派生一个对象"这一步。
     *
     * <p>配置的合法性（{@code max-inflight > 0}）由 {@link ProbeProperties} 的紧凑构造器保证。
     */
    public ProbeService(TcpProbe probe, ProbeProperties properties) {
        this.probe = Objects.requireNonNull(probe, "probe");
        this.maxInflight = properties.limits().maxInflight();
        // fair = true：探测是长任务，非公平模式下短请求会不断插队，长请求可能饿死
        this.inflight = new Semaphore(maxInflight, true);
    }

    /**
     * 在并发闸门内执行一次探测。
     *
     * @throws ServerBusyException 在途探测数已达上限（立即失败，不排队）
     */
    public ProbeResult probe(ProbeTarget target, Duration timeout) {
        if (!inflight.tryAcquire()) {
            throw new ServerBusyException(maxInflight);
        }
        try {
            return probe.probe(target, timeout);
        } finally {
            // 必须在 finally：漏一次释放就永久少一个许可，跑久了服务会把自己锁死
            inflight.release();
        }
    }

    /** 当前剩余许可，用于观测与测试。 */
    public int availablePermits() {
        return inflight.availablePermits();
    }

    public int maxInflight() {
        return maxInflight;
    }
}
