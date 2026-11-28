package com.yueyou.probe.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.yueyou.probe.domain.ProbeResult;
import com.yueyou.probe.domain.ProbeStatus;
import com.yueyou.probe.domain.ProbeTarget;
import com.yueyou.probe.service.TcpProbe;
import com.yueyou.probe.support.TestProperties;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 真实公网域名的连通用例：验证"域名 -> 解析 -> 连接 -> CONNECTED"整条链路。
 *
 * <p>与 {@link TcpProbeImplRealTest} 的区别：那边用本机 IP 和本地 socket，结果完全确定；
 * 这边依赖外网，因此在 DNS 不可用（离线/内网隔离）时用 {@code assumeTrue} 跳过，不制造假失败。
 *
 * <p>排除方式：{@code mvn test -DexcludedGroups=online}。
 */
@Tag("real")
@Tag("online")
class TcpProbeImplOnlineTest {

    /** 默认 www.baidu.com，可用 -Dprobe.online.host=xxx 覆盖（也方便演示 SKIP 分支）。 */
    private static final String PUBLIC_HOST = System.getProperty("probe.online.host", "www.baidu.com");
    private static final int HTTPS_PORT = 443;
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private final TcpProbe probe = new TcpProbeImpl(TestProperties.probe());

    @Test
    void resolvesRealDomainAndConnects() {
        assumeTrue(canResolve(PUBLIC_HOST), () -> "当前环境无法解析 " + PUBLIC_HOST + "（离线或 DNS 受限），跳过在线用例");

        ProbeResult result = probe.probe(new ProbeTarget(PUBLIC_HOST, HTTPS_PORT), TIMEOUT);

        assertThat(result.status()).isEqualTo(ProbeStatus.CONNECTED);
        assertThat(result.connected()).isTrue();
        assertThat(result.resolvedIp()).isNotBlank().isNotEqualTo(PUBLIC_HOST);
        assertThat(result.error()).isNull();
        // 只要求"秒级完成"，不卡死；具体毫秒数受网络抖动影响，不做精确断言
        assertThat(result.latencyMs()).isLessThan(10_000L);
    }

    private static boolean canResolve(String host) {
        try {
            return InetAddress.getAllByName(host).length > 0;
        } catch (UnknownHostException | SecurityException e) {
            return false;
        }
    }
}
