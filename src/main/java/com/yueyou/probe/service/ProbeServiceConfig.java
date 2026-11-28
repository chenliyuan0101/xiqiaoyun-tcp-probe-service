package com.yueyou.probe.service;

import com.yueyou.probe.service.impl.SocketTcpProbe;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 服务层装配：超时规则、并发闸门、批量调度。
 *
 * <p>用显式 {@code @Bean} 而不是在服务类上打 {@code @Service}：
 * 许可数、并发度、预算、超时上限都是构造参数，装配关系一眼可见，
 * 也便于测试时直接 {@code new} 出不同参数组合。
 */
@Configuration
@EnableConfigurationProperties({ProbeTimeoutProperties.class, ProbeLimitsProperties.class})
public class ProbeServiceConfig {

    /** 超时解析规则：单次与批量两个 Controller 共用同一份，避免规则分叉。 */
    @Bean
    public ProbeTimeouts probeTimeouts(ProbeTimeoutProperties properties) {
        return new ProbeTimeouts(properties.defaultTimeoutMs(), properties.maxTimeoutMs());
    }

    @Bean
    public ProbeService probeService(SocketTcpProbe socketTcpProbe, ProbeLimitsProperties properties) {
        return new ProbeService(socketTcpProbe, properties.maxInflight());
    }

    @Bean
    public ProbeBatchService probeBatchService(ProbeService probeService, ProbeLimitsProperties properties) {
        return new ProbeBatchService(
                probeService,
                properties.maxTargetsPerRequest(),
                properties.defaultConcurrency(),
                properties.requestDeadline());
    }
}
