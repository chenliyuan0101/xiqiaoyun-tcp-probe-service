package com.yueyou.probe.service;

/**
 * 服务端并发已满：在途探测数达到上限，本次请求没有获得执行许可。
 *
 * <p>与限流（{@code 429}）语义不同：429 是"你太快，退避"，503 是"我满了，换个实例或稍后重试"。
 * 这里刻意快速失败而不是排队等待——排队会让调用方等得比超时更久，且真实延迟不可预测。
 */
public class ServerBusyException extends RuntimeException {

    public ServerBusyException(int maxInflight) {
        super("server busy: " + maxInflight + " concurrent probes in flight, retry later");
    }
}
