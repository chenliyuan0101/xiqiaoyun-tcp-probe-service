package com.yueyou.probe.service;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 探测执行侧的容量配置，前缀 {@code probe.limits}。
 *
 * @param maxInflight 同时允许执行的探测数上限；吞吐 ≈ {@code maxInflight / p99 单次耗时}
 */
@ConfigurationProperties(prefix = "probe.limits")
public record ProbeLimitsProperties(
        @DefaultValue("64") int maxInflight) {
}
