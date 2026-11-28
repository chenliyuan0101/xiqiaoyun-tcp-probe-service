package com.yueyou.probe.domain;

import java.util.regex.Pattern;

/**
 * 探测目标：主机 + 端口。
 *
 * <p>构造时即完成归一化与校验，因此进入探测引擎的目标一定合法；
 * 非法输入以 {@link IllegalArgumentException} 在边界处快速失败。
 *
 * @param host 主机名或字面 IP；构造时 {@code trim}、剥掉 IPv6 的方括号、
 *             长度 ≤ 253、字符集限 {@code [A-Za-z0-9._:-\[\]]}；不允许空白
 * @param port 端口，取值 1–65535（含端点）
 */
public record ProbeTarget(String host, int port) {

    private static final int MAX_HOST_LENGTH = 253;
    private static final int MIN_PORT = 1;
    private static final int MAX_PORT = 65_535;
    private static final Pattern ALLOWED_HOST = Pattern.compile("^[A-Za-z0-9._:\\-\\[\\]]+$");

    public ProbeTarget {
        host = normalizeHost(host);
        if (port < MIN_PORT || port > MAX_PORT) {
            throw new IllegalArgumentException("port must be in range 1..65535 but was " + port);
        }
    }

    /** 便于日志输出的 {@code host:port} 形式。 */
    public String address() {
        return host + ":" + port;
    }

    private static String normalizeHost(String rawHost) {
        if (rawHost == null) {
            throw new IllegalArgumentException("host must not be null");
        }
        String host = rawHost.trim();
        if (host.isEmpty()) {
            throw new IllegalArgumentException("host must not be blank");
        }
        // 兼容 [::1] 这种带方括号的 IPv6 写法，交给 InetAddress 时去掉方括号
        if (host.length() > 2 && host.charAt(0) == '[' && host.charAt(host.length() - 1) == ']') {
            host = host.substring(1, host.length() - 1);
        }
        if (host.length() > MAX_HOST_LENGTH) {
            throw new IllegalArgumentException("host must not exceed " + MAX_HOST_LENGTH + " characters");
        }
        if (!ALLOWED_HOST.matcher(host).matches()) {
            throw new IllegalArgumentException("host contains unsupported characters: '" + rawHost + "'");
        }
        return host;
    }
}
