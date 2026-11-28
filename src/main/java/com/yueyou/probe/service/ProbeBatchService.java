package com.yueyou.probe.service;

import com.yueyou.probe.domain.ProbeResult;
import com.yueyou.probe.domain.ProbeTarget;
import java.time.Duration;
import java.util.List;

/**
 * 批量探测的编排服务：一次请求内并发探测多个目标。
 *
 * <p>接口与实现分离，原因同 {@link ProbeService}：Controller 不需要知道"用虚拟线程还是线程池"，
 * 也不该知道"预算怎么算"。
 *
 * <p>实现必须满足的四条（对应 {@code ProbeBatchServiceImpl} 的注释）：
 * <ol>
 *   <li>结果与入参**同序**；</li>
 *   <li>批内并发受 {@code concurrency} 限制；</li>
 *   <li>整批受 {@code request-deadline} 约束，超出的目标标 {@code SKIPPED}；</li>
 *   <li>单个目标失败/繁忙不能让整批失败。</li>
 * </ol>
 */
public interface ProbeBatchService {

    /**
     * 并发探测一批目标。
     *
     * @param targets     目标列表（按顺序返回结果）
     * @param timeout     单个目标的连接超时
     * @param concurrency 批内并发度，{@code null} 用默认值；超过目标数时自动收敛
     * @return 与 {@code targets} 同序的结果；永不返回 {@code null} 元素
     * @throws IllegalArgumentException 目标数为空或超过上限
     */
    List<ProbeResult> probeAll(List<ProbeTarget> targets, Duration timeout, Integer concurrency);
}
