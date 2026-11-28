package com.yueyou.probe.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * IP 限流配置，前缀 {@code probe.ratelimit}。
 *
 * <p>用 record + 构造器绑定：配置对象不可变，避免运行期被意外修改；默认值写在声明处，
 * 配置文件里不写也能启动。
 *
 * <p>两个维度：按 IP（隔离单个客户端）与全局（兜住整体吞吐）。默认值取
 * "手动 curl 不会误伤、脚本刷会被拦住"的折中。
 *
 * @param enabled            是否开启限流；关闭后所有请求直接放行（线上应急开关）
 * @param qpsPerIp           单个 IP 每秒补充的令牌数，即稳态允许的请求速率
 * @param burstPerIp         单个 IP 的桶容量，即允许的瞬时突发次数；与 qps 无大小关系
 * @param globalQps          整个服务每秒允许的请求数（所有 IP 共享）
 * @param globalBurst        全局桶容量，即整机允许的瞬时突发次数
 * @param trustForwardedFor  是否信任 {@code X-Forwarded-For}；该头可伪造，只有部署在可信代理后才可开启
 * @param maxTrackedIps      最多跟踪多少个 IP，达到上限后新 IP 直接拒绝（保护内存）
 * @param idleTtl            满桶且空闲超过该时长后回收
 */
@ConfigurationProperties(prefix = "probe.ratelimit")
public record RateLimitProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("10") int qpsPerIp,
        @DefaultValue("20") int burstPerIp,
        @DefaultValue("200") int globalQps,
        @DefaultValue("400") int globalBurst,
        @DefaultValue("false") boolean trustForwardedFor,
        @DefaultValue("10000") int maxTrackedIps,
        @DefaultValue("10m") Duration idleTtl,
        @DefaultValue("1000") int cleanIntervalRequests) {

    /**
     * 校验放在紧凑构造器里：限流参数写错时**启动即失败**，而不是跑起来后发现限流失效。
     *
     * <p>限流器本身不再重复校验，它们只负责"按配置造桶"。
     */
    public RateLimitProperties {
        if (qpsPerIp <= 0) {
            throw new IllegalArgumentException("qps-per-ip must be positive but was " + qpsPerIp);
        }
        if (burstPerIp <= 0) {
            throw new IllegalArgumentException("burst-per-ip must be positive but was " + burstPerIp);
        }
        if (globalQps <= 0) {
            throw new IllegalArgumentException("global-qps must be positive but was " + globalQps);
        }
        if (globalBurst <= 0) {
            throw new IllegalArgumentException("global-burst must be positive but was " + globalBurst);
        }
        if (maxTrackedIps <= 0) {
            throw new IllegalArgumentException("max-tracked-ips must be positive but was " + maxTrackedIps);
        }
        if (idleTtl.isNegative() || idleTtl.isZero()) {
            throw new IllegalArgumentException("idle-ttl must be positive but was " + idleTtl);
        }
        if (cleanIntervalRequests <= 0) {
            throw new IllegalArgumentException("clean-interval-requests must be positive but was "
                    + cleanIntervalRequests);
        }
    }
}
