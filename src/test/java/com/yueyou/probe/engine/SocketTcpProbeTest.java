package com.yueyou.probe.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.yueyou.probe.domain.ProbeResult;
import com.yueyou.probe.domain.ProbeStatus;
import com.yueyou.probe.domain.ProbeTarget;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * 用真实的本地 socket 验证探测语义，不对被测类做 mock：
 * 起一个监听端口验证"通"，关掉端口验证"拒绝"，用 TEST-NET 地址验证超时。
 */
class SocketTcpProbeTest {

    private static final Duration TIMEOUT = Duration.ofMillis(800);

    private final TcpProbe probe = new SocketTcpProbe();

    @Test
    void connectsToListeningPort() throws IOException {
        try (ServerSocket server = new ServerSocket(0, 8, InetAddress.getLoopbackAddress())) {
            ProbeResult result = probe.probe(new ProbeTarget("127.0.0.1", server.getLocalPort()), TIMEOUT);

            assertThat(result.status()).isEqualTo(ProbeStatus.CONNECTED);
            assertThat(result.connected()).isTrue();
            assertThat(result.resolvedIp()).isEqualTo("127.0.0.1");
            assertThat(result.error()).isNull();
            assertThat(result.latencyMs()).isGreaterThanOrEqualTo(0);
            assertThat(result.target().port()).isEqualTo(server.getLocalPort());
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
    void acceptsIpv6LiteralTarget() {
        ProbeTarget target = new ProbeTarget("[::1]", 1);

        assertThat(target.host()).isEqualTo("::1");
    }

    @Test
    void rejectsInvalidTargetsBeforeProbing() {
        assertThatThrownBy(() -> new ProbeTarget(" ", 80)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProbeTarget("host with space", 80)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProbeTarget("example.com; rm -rf /", 80)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProbeTarget("example.com", 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProbeTarget("example.com", 65_536)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void treatsNonPositiveTimeoutAsMinimalInsteadOfHanging() {
        try (ServerSocket server = new ServerSocket(0, 8, InetAddress.getLoopbackAddress())) {
            ProbeResult result = probe.probe(new ProbeTarget("127.0.0.1", server.getLocalPort()), Duration.ofMillis(0));

            assertThat(result.status()).isEqualTo(ProbeStatus.CONNECTED);
        } catch (IOException e) {
            throw new AssertionError("failed to start local server", e);
        }
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }
}
