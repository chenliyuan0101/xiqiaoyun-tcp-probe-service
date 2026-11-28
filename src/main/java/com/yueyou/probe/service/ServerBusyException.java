package com.yueyou.probe.service;

/**
 * 服务端并发已满：等待了预定时间仍未拿到执行许可，本次请求被拒绝。
 *
 * <p>与限流（{@code 429}）语义不同：429 是"你太快，退避"，503 是"我满了，换个实例或稍后重试"。
 *
 * <p>为什么先等一小段时间再拒绝：瞬时的并发抖动用排队吸收，比直接 503 对调用方友好；
 * 但等待必须有上界（{@code probe.limits.max-wait-millis}），否则就是把"快速失败"换成"请求堆积"。
 *
 * <p>等待了多久**不写进 message**：对外暴露的信息越少越好（调用方的动作只有"换实例/退避"），
 * 具体排队时长由 {@code ProbeServiceImpl} 打进服务端日志，通过 {@link #waitedMillis()} 取用。
 */
public class ServerBusyException extends RuntimeException {

    private final int maxInflight;
    private final long waitedMillis;
    private final boolean interrupted;

    public ServerBusyException(int maxInflight, long waitedMillis, boolean interrupted) {
        super(interrupted
                ? "server busy: interrupted while waiting for an in-flight permit (max=" + maxInflight + ")"
                : "server busy: " + maxInflight + " concurrent probes in flight, retry later");
        this.maxInflight = maxInflight;
        this.waitedMillis = waitedMillis;
        this.interrupted = interrupted;
    }

    /** 允许的最大在途数（即配置的 max-inflight）。 */
    public int maxInflight() {
        return maxInflight;
    }

    /** 被拒绝前等待了多久（毫秒）。 */
    public long waitedMillis() {
        return waitedMillis;
    }

    /** 是否因为线程被中断而放弃等待（批量请求预算耗尽时会这样）。 */
    public boolean interrupted() {
        return interrupted;
    }
}
