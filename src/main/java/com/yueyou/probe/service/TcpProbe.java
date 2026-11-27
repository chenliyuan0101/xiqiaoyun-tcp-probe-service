package com.yueyou.probe.service;

import com.yueyou.probe.domain.ProbeResult;
import com.yueyou.probe.domain.ProbeTarget;
import java.time.Duration;

/**
 * TCP 连通性探测。
 *
 * <p>实现必须自行完成连接动作（不得依赖第三方探测组件），并且：
 * <ul>
 *   <li>不对外抛异常描述"探测不通"，失败一律体现在 {@link ProbeResult} 中；</li>
 *   <li>在给定的超时预算内返回；</li>
 *   <li>不泄漏 socket 等资源。</li>
 * </ul>
 */
public interface TcpProbe {

    /**
     * 对单个目标做一次 TCP 连接探测。
     *
     * @param target  已校验的目标
     * @param timeout 连接超时预算，必须为正
     * @return 探测结果，永不为 {@code null}
     */
    ProbeResult probe(ProbeTarget target, Duration timeout);
}
