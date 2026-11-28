package com.yueyou.probe;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * 启动类。
 *
 * <p>{@code @ConfigurationPropertiesScan} 让 {@code @ConfigurationProperties} record
 * 自己成为 bean，不再需要为每个配置类写 {@code @EnableConfigurationProperties} 或装配类。
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class TcpProbeServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(TcpProbeServiceApplication.class, args);
    }

}
