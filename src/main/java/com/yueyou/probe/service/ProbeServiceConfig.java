package com.yueyou.probe.service;

import com.yueyou.probe.service.impl.SocketTcpProbe;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 探测服务装配：把无状态的 {@link TcpProbe} 实现包进一层并发闸门。
 *
 * <p>用显式 {@code @Bean} 而不是在 {@link ProbeService} 上打 {@code @Service}：
 * 许可数是构造参数，装配关系一眼可见。
 */
@Configuration
@EnableConfigurationProperties(ProbeLimitsProperties.class)
public class ProbeServiceConfig {

    @Bean
    public ProbeService probeService(SocketTcpProbe socketTcpProbe, ProbeLimitsProperties properties) {
        return new ProbeService(socketTcpProbe, properties.maxInflight());
    }
}
