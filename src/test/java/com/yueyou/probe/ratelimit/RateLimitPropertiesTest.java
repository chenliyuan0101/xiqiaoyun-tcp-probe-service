package com.yueyou.probe.ratelimit;

import com.yueyou.probe.config.RateLimitProperties;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import com.yueyou.probe.config.ClockConfig;
import org.springframework.context.annotation.Import;

/**
 * 配置绑定用例：证明 record + {@code @DefaultValue} 在"配置文件什么都不写"时也能起得来，
 * 并且外部属性可以覆盖默认值。
 *
 * <p>用 {@link ApplicationContextRunner} 而不是 {@code @SpringBootTest}：
 * 不加载 application.yaml、不启动 Web 容器，几百毫秒内验证绑定契约。
 */
@Tag("stub")
class RateLimitPropertiesTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesRegistration.class);

    /**
     * 迷你上下文：注册配置属性 + 两个限流器 bean。
     *
     * <p>主应用靠 {@code @ConfigurationPropertiesScan} + 组件扫描自动完成，这里没有那两个机制，
     * 所以显式打开（属性用 {@code @EnableConfigurationProperties}，bean 用 {@code @Import}）。
     */
    @Configuration
    @EnableConfigurationProperties(RateLimitProperties.class)
    @Import({IpRateLimiter.class, GlobalRateLimiter.class, ClockConfig.class})
    static class PropertiesRegistration {
    }

    @Test
    void appliesDefaultsWhenNothingIsConfigured() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();

            RateLimitProperties properties = context.getBean(RateLimitProperties.class);
            assertThat(properties.enabled()).isTrue();
            assertThat(properties.qpsPerIp()).isEqualTo(10);
            assertThat(properties.burstPerIp()).isEqualTo(20);
            assertThat(properties.globalQps()).isEqualTo(200);
            assertThat(properties.globalBurst()).isEqualTo(400);
            assertThat(properties.trustForwardedFor()).isFalse();
            assertThat(properties.maxTrackedIps()).isEqualTo(10_000);
            assertThat(properties.idleTtl()).isEqualTo(Duration.ofMinutes(10));

            // 两个限流器都要能按默认值装配出来
            assertThat(context.getBean(IpRateLimiter.class)).isNotNull();
            assertThat(context.getBean(GlobalRateLimiter.class)).isNotNull();
        });
    }

    @Test
    void bindsConfiguredValues() {
        runner.withPropertyValues(
                        "probe.ratelimit.enabled=false",
                        "probe.ratelimit.qps-per-ip=3",
                        "probe.ratelimit.burst-per-ip=5",
                        "probe.ratelimit.global-qps=50",
                        "probe.ratelimit.global-burst=80",
                        "probe.ratelimit.trust-forwarded-for=true",
                        "probe.ratelimit.max-tracked-ips=42",
                        "probe.ratelimit.idle-ttl=30s")
                .run(context -> {
                    assertThat(context).hasNotFailed();

                    RateLimitProperties properties = context.getBean(RateLimitProperties.class);
                    assertThat(properties.enabled()).isFalse();
                    assertThat(properties.qpsPerIp()).isEqualTo(3);
                    assertThat(properties.burstPerIp()).isEqualTo(5);
                    assertThat(properties.globalQps()).isEqualTo(50);
                    assertThat(properties.globalBurst()).isEqualTo(80);
                    assertThat(properties.trustForwardedFor()).isTrue();
                    assertThat(properties.maxTrackedIps()).isEqualTo(42);
                    assertThat(properties.idleTtl()).isEqualTo(Duration.ofSeconds(30));
                });
    }
}
