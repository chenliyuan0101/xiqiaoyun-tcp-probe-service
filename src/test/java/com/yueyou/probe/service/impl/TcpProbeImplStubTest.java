package com.yueyou.probe.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import com.yueyou.probe.domain.ProbeResult;
import com.yueyou.probe.domain.ProbeStatus;
import com.yueyou.probe.domain.ProbeTarget;
import com.yueyou.probe.service.TcpProbe;
import com.yueyou.probe.support.TestProperties;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 虚拟测试：通过 {@link TcpProbeImpl.SocketFactory} 注入受控 socket，不碰任何网络，穷举"异常到状态"的映射。
 *
 * <p>与 {@link TcpProbeImplRealTest}（真实连接）互补：真实用例证明"确实能连上/被拒绝"，
 * 这里证明"每一种失败都被归到了正确的状态"，包括真实环境很难刻意构造的分支。
 */
@Tag("stub")
class TcpProbeImplStubTest {

    private static final ProbeTarget LOOPBACK_TARGET = new ProbeTarget("127.0.0.1", 8080);
    private static final Duration TIMEOUT = Duration.ofSeconds(1);

    @Test
    void reportsRefusedForConnectionRefusedMessage() {
        TcpProbe probe = new TcpProbeImpl(TestProperties.probe(), () ->
                stubSocket(new ConnectException("Connection refused: connect"), new AtomicBoolean()));

        ProbeResult result = probe.probe(LOOPBACK_TARGET, TIMEOUT);

        assertThat(result.status()).isEqualTo(ProbeStatus.REFUSED);
        assertThat(result.error()).contains("refused");
    }

    @Test
    void treatsNonRefusedConnectExceptionAsUnreachable() {
        // 有些平台的 ConnectException 描述的是"连接超时/无响应"，语义上是不可达而不是端口没开
        TcpProbe probe = new TcpProbeImpl(TestProperties.probe(), () ->
                stubSocket(new ConnectException("Connection timed out: no further information"), new AtomicBoolean()));

        ProbeResult result = probe.probe(LOOPBACK_TARGET, TIMEOUT);

        assertThat(result.status()).isEqualTo(ProbeStatus.UNREACHABLE);
    }

    @Test
    void reportsTimeoutForSocketTimeoutException() {
        TcpProbe probe = new TcpProbeImpl(TestProperties.probe(), () ->
                stubSocket(new SocketTimeoutException("connect timed out"), new AtomicBoolean()));

        ProbeResult result = probe.probe(LOOPBACK_TARGET, TIMEOUT);

        assertThat(result.status()).isEqualTo(ProbeStatus.TIMEOUT);
        assertThat(result.error()).contains("1000ms");
    }

    @Test
    void reportsUnreachableForNoRouteToHost() {
        TcpProbe probe = new TcpProbeImpl(TestProperties.probe(), () ->
                stubSocket(new NoRouteToHostException("No route to host"), new AtomicBoolean()));

        ProbeResult result = probe.probe(LOOPBACK_TARGET, TIMEOUT);

        assertThat(result.status()).isEqualTo(ProbeStatus.UNREACHABLE);
    }

    @Test
    void reportsUnreachableForOtherIoFailure() {
        TcpProbe probe = new TcpProbeImpl(TestProperties.probe(), () ->
                stubSocket(new IOException("connection reset by peer"), new AtomicBoolean()));

        ProbeResult result = probe.probe(LOOPBACK_TARGET, TIMEOUT);

        assertThat(result.status()).isEqualTo(ProbeStatus.UNREACHABLE);
        assertThat(result.error()).contains("reset");
    }

    @Test
    void reportsUnreachableWhenSocketCannotBeCreated() {
        TcpProbe probe = new TcpProbeImpl(TestProperties.probe(), () -> {
            throw new IOException("too many open files");
        });

        ProbeResult result = probe.probe(LOOPBACK_TARGET, TIMEOUT);

        assertThat(result.status()).isEqualTo(ProbeStatus.UNREACHABLE);
        assertThat(result.error()).contains("too many open files");
    }

    @Test
    void closesSocketEvenWhenConnectFails() {
        AtomicBoolean closed = new AtomicBoolean(false);
        TcpProbe probe = new TcpProbeImpl(TestProperties.probe(), () ->
                stubSocket(new ConnectException("Connection refused: connect"), closed));

        probe.probe(LOOPBACK_TARGET, TIMEOUT);

        assertThat(closed).as("失败路径也必须关闭 socket，否则会泄漏文件描述符").isTrue();
    }

    private static Socket stubSocket(IOException failureToThrow, AtomicBoolean closedFlag) {
        return new Socket() {
            @Override
            public void connect(SocketAddress endpoint, int timeout) throws IOException {
                if (failureToThrow != null) {
                    throw failureToThrow;
                }
            }

            @Override
            public void close() {
                closedFlag.set(true);
            }
        };
    }
}
