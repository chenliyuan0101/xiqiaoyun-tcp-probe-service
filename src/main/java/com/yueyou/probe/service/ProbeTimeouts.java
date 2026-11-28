package com.yueyou.probe.service;

import java.time.Duration;

/**
 * 超时参数的解析规则：缺省值、上限截断、非法值拒绝。
 *
 * <p>单次与批量两个接口共用同一套规则，抽出来避免两边各写一份后逐渐分叉
 * （例如一边允许 0、另一边拒绝）。
 *
 * <p>规则：
 * <ul>
 *   <li>{@code null} → 默认值；</li>
 *   <li>{@code <= 0} → {@link IllegalArgumentException}（controller 映射 400）；</li>
 *   <li>{@code > 上限} → 截断到上限（超时是性能旋钮，不是错误输入，不报错）。</li>
 * </ul>
 */
public record ProbeTimeouts(int defaultTimeoutMs, int maxTimeoutMs) {

    public ProbeTimeouts {
        if (defaultTimeoutMs <= 0) {
            throw new IllegalArgumentException("default-timeout-ms must be positive but was " + defaultTimeoutMs);
        }
        if (maxTimeoutMs < defaultTimeoutMs) {
            throw new IllegalArgumentException("max-timeout-ms (" + maxTimeoutMs
                    + ") must be >= default-timeout-ms (" + defaultTimeoutMs + ")");
        }
    }

    public Duration resolve(Integer requestedTimeoutMs) {
        if (requestedTimeoutMs == null) {
            return Duration.ofMillis(defaultTimeoutMs);
        }
        if (requestedTimeoutMs <= 0) {
            throw new IllegalArgumentException("timeoutMs must be positive but was " + requestedTimeoutMs);
        }
        return Duration.ofMillis(Math.min(requestedTimeoutMs, maxTimeoutMs));
    }
}
