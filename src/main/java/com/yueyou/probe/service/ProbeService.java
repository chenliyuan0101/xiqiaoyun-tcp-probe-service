package com.yueyou.probe.service;

import com.yueyou.probe.domain.ProbeResult;
import com.yueyou.probe.domain.ProbeTarget;
import java.time.Duration;

/**
 * 单目标探测的编排服务：在真正的探测动作外加上并发闸门。
 *
 * <p>接口放在 {@code service} 包、实现放在 {@code service.impl}，目的有两个：
 * <ul>
 *   <li>Controller 只依赖接口，看不到"用信号量还是线程池"这类实现细节；</li>
 *   <li>需要替换执行模型（比如改异步/排队）时接口不动，换一个实现即可。</li>
 * </ul>
 *
 * <p>实现必须满足：
 * <ul>
 *   <li>拿不到执行许可时**立即**失败（抛 {@link ServerBusyException}），不排队；</li>
 *   <li>无论探测成功、失败还是抛异常，许可都要归还；</li>
 *   <li>不把 HTTP 概念带进来（状态码由 controller 翻译）。</li>
 * </ul>
 */
public interface ProbeService {

    /**
     * 在并发闸门内执行一次探测。
     *
     * @throws ServerBusyException 在途探测数已达上限
     */
    ProbeResult probe(ProbeTarget target, Duration timeout);

    /** 当前剩余许可，用于观测与测试。 */
    int availablePermits();

    /** 许可总数（即配置的 max-inflight）。 */
    int maxInflight();
}
