package com.yueyou.probe.config;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 时钟 bean。
 *
 * <p>限流器需要 {@link Clock}（测试要注入可推进的假时钟），把它做成 bean 之后，
 * 限流器就能用 {@code @RequiredArgsConstructor} 直接拿到，而不必在构造器里写 {@code Clock.systemUTC()}。
 */
@Configuration
public class ClockConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
