package com.yueyou.probe.service.impl;

import com.yueyou.probe.config.ProbeProperties;
import com.yueyou.probe.domain.ProbeResult;
import com.yueyou.probe.domain.ProbeStatus;
import com.yueyou.probe.domain.ProbeTarget;
import com.yueyou.probe.service.TcpProbe;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NoRouteToHostException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * {@link TcpProbe} 的实现：基于 JDK {@link Socket} 的 TCP 连接探测。
 *
 * <p>设计要点：
 * <ul>
 *   <li><b>探测语义</b>：能完成三次握手即视为连通，不发送也不读取任何应用层数据；</li>
 *   <li><b>DNS 与连接分离</b>：先解析得到 IP 并记录，便于区分"域名解析失败"和"连接失败"；</li>
 *   <li><b>多地址回退</b>：域名解析出多个 IP 时逐个尝试，任一成功即返回，全部失败则返回最后一次失败结果；</li>
 *   <li><b>单调时钟</b>：耗时用 {@link System#nanoTime()} 计算，不受系统校时影响；</li>
 *   <li><b>资源安全</b>：socket 一律 try-with-resources 关闭，不读取流，避免阻塞在 close 上。</li>
 * </ul>
 *
 * <p>本类无状态、线程安全，可作为单例被并发复用。
 */
@Service
public final class TcpProbeImpl implements TcpProbe {

    private final ProbeProperties properties;
    private final SocketFactory socketFactory;

    /**
     * 生产用构造器：socket 由 JDK 创建，超时边界来自配置 {@code probe.engine.*}。
     *
     * <p>标 {@code @Autowired} 是因为本类有**两个**构造器（另一个给测试注入假 socket），
     * 容器无法自己判断用哪个；其余类都是单构造器，交给 {@code @RequiredArgsConstructor} 即可。
     */
    @Autowired
    public TcpProbeImpl(ProbeProperties properties) {
        this(properties, Socket::new);
    }

    /** 测试用构造器：注入受控 socket，隔离真实网络。 */
    TcpProbeImpl(ProbeProperties properties, SocketFactory socketFactory) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.socketFactory = Objects.requireNonNull(socketFactory, "socketFactory");
    }

    @Override
    public ProbeResult probe(ProbeTarget target, Duration timeout) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(timeout, "timeout");

        int timeoutMillis = toTimeoutMillis(timeout);
        long startedAt = System.nanoTime();

        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(target.host());
        } catch (UnknownHostException e) {
            return ProbeResult.failed(target, ProbeStatus.DNS_FAILURE, elapsedMillis(startedAt), null,
                    "cannot resolve host: " + target.host());
        } catch (SecurityException e) {
            return ProbeResult.failed(target, ProbeStatus.INVALID_TARGET, elapsedMillis(startedAt), null,
                    "resolution denied by security policy: " + e.getMessage());
        }

        if (addresses.length == 0) {
            return ProbeResult.failed(target, ProbeStatus.INVALID_TARGET, elapsedMillis(startedAt), null,
                    "host resolved to no address: " + target.host());
        }

        ProbeResult lastFailure = null;
        for (InetAddress address : addresses) {
            ProbeResult result = connect(target, address, timeoutMillis);
            if (result.connected()) {
                return result;
            }
            lastFailure = result;
        }
        return lastFailure;
    }

    /** 对单个已解析地址发起一次连接尝试；任何失败都转换成一个 {@link ProbeResult}。 */
    private ProbeResult connect(ProbeTarget target, InetAddress address, int timeoutMillis) {
        String ip = address.getHostAddress();
        long startedAt = System.nanoTime();
        try (Socket socket = socketFactory.create()) {
            socket.connect(new InetSocketAddress(address, target.port()), timeoutMillis);
            return ProbeResult.connected(target, elapsedMillis(startedAt), ip);
        } catch (SocketTimeoutException e) {
            return ProbeResult.failed(target, ProbeStatus.TIMEOUT, elapsedMillis(startedAt), ip,
                    "connect timed out after " + timeoutMillis + "ms");
        } catch (ConnectException e) {
            String message = messageOf(e, "connection failed");
            // 拒绝连接是"端口没开"，与"网络不通"是两回事，尽量按操作系统给出的原因区分
            String normalized = message.toLowerCase(Locale.ROOT);
            ProbeStatus status = normalized.contains("refused") ? ProbeStatus.REFUSED : ProbeStatus.UNREACHABLE;
            return ProbeResult.failed(target, status, elapsedMillis(startedAt), ip, message);
        } catch (NoRouteToHostException e) {
            return ProbeResult.failed(target, ProbeStatus.UNREACHABLE, elapsedMillis(startedAt), ip,
                    messageOf(e, "no route to host"));
        } catch (IOException e) {
            return ProbeResult.failed(target, ProbeStatus.UNREACHABLE, elapsedMillis(startedAt), ip,
                    messageOf(e, "connection failed: " + e.getClass().getSimpleName()));
        }
    }

    private int toTimeoutMillis(Duration timeout) {
        int min = properties.engine().minTimeoutMs();
        long millis = timeout.toMillis();
        if (millis < min) {
            return min;
        }
        return (int) Math.min(millis, properties.engine().maxTimeoutMs());
    }

    private static long elapsedMillis(long startedAtNanos) {
        return (System.nanoTime() - startedAtNanos) / 1_000_000L;
    }

    private static String messageOf(Exception e, String fallback) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? fallback : message;
    }

    /**
     * 创建 {@link Socket} 的接缝：生产用 {@code Socket::new}，测试注入受控 socket。
     *
     * <p>刻意做成**嵌套的包内接口**而不是独立文件：它是本实现自己的可测性细节，
     * 不该出现在 {@code service} 接口包里；放在这里也让 {@code service.impl} 下保持
     * "只有 {@code *Impl} 类"这一条命名规则。
     */
    @FunctionalInterface
    interface SocketFactory {

        Socket create() throws IOException;
    }
}
