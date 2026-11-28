package com.yueyou.probe.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.yueyou.probe.domain.ProbeResult;
import com.yueyou.probe.domain.ProbeStatus;
import com.yueyou.probe.domain.ProbeTarget;
import com.yueyou.probe.service.TcpProbe;
import com.yueyou.probe.support.TestProperties;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 真实连接测试：用真实的本地 socket 验证探测语义，不对被测类做任何 mock：
 * 起一个监听端口验证"通"（IP 与主机名两种写法），关掉端口验证"拒绝"，用 TEST-NET 地址验证超时。
 *
 * <p>不在这里重复验证"异常 → 状态"的映射——那是 {@link TcpProbeImplStubTest} 的职责；
 * 也不重复验证 HTTP 契约——那是 {@code ProbeHttpEndToEndTest} 的职责。
 */
@Tag("real")
class TcpProbeImplRealTest {

    private static final Duration TIMEOUT = Duration.ofMillis(800);

    private final TcpProbe probe = new TcpProbeImpl(TestProperties.probe());

    @ParameterizedTest(name = "host={0}")
    @ValueSource(strings = {"127.0.0.1", "localhost"})
    void connectsToRealListener(String host) throws IOException {
        try (ServerSocket server = new ServerSocket(0, 8, InetAddress.getLoopbackAddress())) {
            ProbeResult result = probe.probe(new ProbeTarget(host, server.getLocalPort()), TIMEOUT);

            assertThat(result.status()).isEqualTo(ProbeStatus.CONNECTED);
            assertThat(result.connected()).isTrue();
            assertThat(result.error()).isNull();
            assertThat(result.latencyMs()).isGreaterThanOrEqualTo(0);
            assertThat(result.target().port()).isEqualTo(server.getLocalPort());
            // resolvedIp 必须是 IP 字面量：传 localhost 时要真的解析过
            assertThat(result.resolvedIp()).matches("^[0-9a-fA-F:.]+$");
        }
    }

    @Test
    void reportsRefusedForClosedPort() throws IOException {
        int closedPort = findFreePort();

        ProbeResult result = probe.probe(new ProbeTarget("127.0.0.1", closedPort), TIMEOUT);

        assertThat(result.status()).isEqualTo(ProbeStatus.REFUSED);
        assertThat(result.connected()).isFalse();
        assertThat(result.resolvedIp()).isEqualTo("127.0.0.1");
        assertThat(result.error()).isNotBlank();
    }

    @Test
    void reportsDnsFailureForUnresolvableHost() {
        // .invalid 是 RFC 6761 保留的顶级域，保证永远解析失败
        ProbeResult result = probe.probe(new ProbeTarget("no-such-host.invalid", 80), TIMEOUT);

        assertThat(result.status()).isEqualTo(ProbeStatus.DNS_FAILURE);
        assertThat(result.resolvedIp()).isNull();
        assertThat(result.error()).contains("no-such-host.invalid");
    }

    @Test
    @Timeout(10)
    void doesNotBlockLongerThanTimeoutForSilentlyDroppedAddress() {
        // 192.0.2.0/24 是 RFC 5737 保留的 TEST-NET-1，正常网络下不可达；
        // 不同网络环境可能表现为超时或不可达，这里只断言"不会成功"且耗时受控。
        Duration budget = Duration.ofMillis(300);

        ProbeResult result = probe.probe(new ProbeTarget("192.0.2.1", 81), budget);

        assertThat(result.status()).isIn(ProbeStatus.TIMEOUT, ProbeStatus.UNREACHABLE);
        assertThat(result.latencyMs()).isLessThan(budget.toMillis() * 3);
        if (result.status() == ProbeStatus.TIMEOUT) {
            assertThat(result.latencyMs()).isGreaterThanOrEqualTo(budget.toMillis() - 50);
        }
    }

    @Test
    void treatsNonPositiveTimeoutAsMinimalInsteadOfHanging() {
        try (ServerSocket server = new ServerSocket(0, 8, InetAddress.getLoopbackAddress())) {
            ProbeResult result = probe.probe(new ProbeTarget("127.0.0.1", server.getLocalPort()), Duration.ofMillis(0));

            // 0 被夹到 1ms：本机握手通常来得及（CONNECTED），机器繁忙时也可能刚好超时（TIMEOUT）。
            // 这里真正要守住的是"不会把 0 当成无限等待"——所以断言耗时上界，而不是死盯状态。
            assertThat(result.latencyMs())
                    .as("0 超时必须被夹到最小预算，而不是无限等待")
                    .isLessThan(500);
            assertThat(result.status()).isIn(ProbeStatus.CONNECTED, ProbeStatus.TIMEOUT);
        } catch (IOException e) {
            throw new AssertionError("failed to start local server", e);
        }
    }

    /** 目标对象的归一化与拒绝规则（探测前就会发生，因此放在真实探测的入口类里）。 */
    @Test
    void normalizesAndValidatesTargetsBeforeProbing() {
        assertThat(new ProbeTarget("[::1]", 1).host()).isEqualTo("::1");

        assertThatThrownBy(() -> new ProbeTarget(" ", 80)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProbeTarget("host with space", 80)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProbeTarget("example.com; rm -rf /", 80)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProbeTarget("example.com", 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProbeTarget("example.com", 65_536)).isInstanceOf(IllegalArgumentException.class);
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }
}
