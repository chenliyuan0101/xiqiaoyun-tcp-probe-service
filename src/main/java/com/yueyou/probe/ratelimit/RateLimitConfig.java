package com.yueyou.probe.ratelimit;

import java.time.Clock;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 限流器装配。
 *
 * <p>用显式 {@code @Bean} 而不是在限流器上打 {@code @Component}：
 * 时钟是构造参数，显式装配能清楚表达"生产用系统时钟"这件事。
 *
 * <p>两个桶的职责不同，不能合并：
 * <ul>
 *   <li>{@code ipRateLimiter}：每个 IP 一个桶，隔离单个客户端；</li>
 *   <li>{@code globalRateLimiter}：全服务共用一个桶，限制整机吞吐。</li>
 * </ul>
 */
@Configuration
@EnableConfigurationProperties(RateLimitProperties.class)
public class RateLimitConfig {

    @Bean
    public IpRateLimiter ipRateLimiter(RateLimitProperties properties) {
        return new IpRateLimiter(
                properties.qpsPerIp(),
                properties.burstPerIp(),
                properties.maxTrackedIps(),
                properties.idleTtl(),
                Clock.systemUTC());
    }

    @Bean
    public GlobalRateLimiter globalRateLimiter(RateLimitProperties properties) {
        return new GlobalRateLimiter(
                properties.globalQps(),
                properties.globalBurst(),
                Clock.systemUTC());
    }
}
