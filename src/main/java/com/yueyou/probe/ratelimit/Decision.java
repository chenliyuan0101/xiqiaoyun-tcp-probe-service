package com.yueyou.probe.ratelimit;

/**
 * 一次限流判定的结果。
 *
 * @param allowed           是否放行
 * @param remaining         放行时桶内剩余令牌数（向下取整），拒绝时为 0
 * @param retryAfterSeconds 拒绝时建议的重试间隔（秒，向上取整，最小 1）
 */
public record Decision(boolean allowed, int remaining, long retryAfterSeconds) {

    public static Decision allowed(int remaining) {
        return new Decision(true, Math.max(0, remaining), 0);
    }

    public static Decision rejected(long retryAfterSeconds) {
        return new Decision(false, 0, Math.max(1, retryAfterSeconds));
    }
}
