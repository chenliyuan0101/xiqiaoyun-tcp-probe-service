package com.yueyou.probe.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/**
 * 把 {@code probe.*} 的默认值钉死：这些数字写在 docs/timeout.md 里，
 * 一旦有人改了 {@code @DefaultValue} 而没改文档，这里会先红。
 */
@Tag("stub")
class ProbePropertiesTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesRegistration.class);

    @Configuration
    @EnableConfigurationProperties(ProbeProperties.class)
    static class PropertiesRegistration {
    }

    @Test
    void appliesDocumentedDefaults() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            ProbeProperties properties = context.getBean(ProbeProperties.class);

            assertThat(properties.defaultTimeoutMs()).isEqualTo(2000);
            assertThat(properties.maxTimeoutMs()).isEqualTo(10_000);
            assertThat(properties.limits().maxInflight()).isEqualTo(64);
            assertThat(properties.limits().maxWaitMillis()).isEqualTo(200);
            assertThat(properties.limits().maxTargetsPerRequest()).isEqualTo(20);
            assertThat(properties.limits().defaultConcurrency()).isEqualTo(8);
            assertThat(properties.limits().requestDeadline()).isEqualTo(Duration.ofSeconds(10));
            assertThat(properties.engine().minTimeoutMs()).isEqualTo(1);
            assertThat(properties.engine().maxTimeoutMs()).isEqualTo(60_000);
        });
    }

    @Test
    void bindsOverridesFromProperties() {
        runner.withPropertyValues(
                        "probe.default-timeout-ms=500",
                        "probe.max-timeout-ms=3000",
                        "probe.limits.max-inflight=8",
                        "probe.limits.max-wait-millis=0",
                        "probe.limits.request-deadline=5s",
                        "probe.engine.min-timeout-ms=5",
                        "probe.engine.max-timeout-ms=9000")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    ProbeProperties properties = context.getBean(ProbeProperties.class);

                    assertThat(properties.defaultTimeoutMs()).isEqualTo(500);
                    assertThat(properties.maxTimeoutMs()).isEqualTo(3000);
                    assertThat(properties.limits().maxInflight()).isEqualTo(8);
                    assertThat(properties.limits().maxWaitMillis()).isZero();
                    assertThat(properties.limits().requestDeadline()).isEqualTo(Duration.ofSeconds(5));
                    assertThat(properties.engine().minTimeoutMs()).isEqualTo(5);
                    assertThat(properties.engine().maxTimeoutMs()).isEqualTo(9000);
                });
    }

    @Test
    void rejectsInvalidTimeoutsAtStartup() {
        // 上限小于默认值：默认值永远会被截断，属于配置错误
        assertThatThrownBy(() -> new ProbeProperties(2000, 1000,
                new ProbeProperties.Limits(64, 200, 20, 8, Duration.ofSeconds(10)),
                new ProbeProperties.Engine(1, 60_000)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-timeout-ms");

        assertThatThrownBy(() -> new ProbeProperties(2000, 10_000,
                new ProbeProperties.Limits(64, -1, 20, 8, Duration.ofSeconds(10)),
                new ProbeProperties.Engine(1, 60_000)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-wait-millis");

        assertThatThrownBy(() -> new ProbeProperties(2000, 10_000,
                new ProbeProperties.Limits(64, 200, 20, 8, Duration.ofSeconds(10)),
                new ProbeProperties.Engine(900, 100)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must be >= min-timeout-ms");
    }
}
