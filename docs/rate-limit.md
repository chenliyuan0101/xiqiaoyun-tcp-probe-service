# 限流实现说明（L1：IP + 全局 QPS；L2：在途并发）

> 范围：两层防护。**L1 限制"频率"**（按 IP + 全局，429）；**L2 限制"同时在跑多少"**（在途并发，503）。
> 两者互补：限流管不住慢探测堆积，闸门管不住高频短请求。
> 代码位置：`src/main/java/com/yueyou/probe/ratelimit/`

---

## 1. 要解决的问题

对外暴露一个探测接口后，有四类流量会伤害服务本身：

| 场景 | 后果 | 由哪一层挡 |
| --- | --- | --- |
| 脚本误配（`while true; do curl ...; done`） | 每秒几百个请求，Tomcat 线程被占满 | IP 桶 |
| 把服务当端口扫描器用 | 变成打别人的工具，本机 fd 也被打爆 | IP 桶 |
| 单客户端刷接口做压测 | 其他客户端被拖慢，无法区分"我的 bug"还是"别人在刷" | IP 桶 |
| **多 IP 分布式刷**（换 IP 绕过单机额度） | 单 IP 额度失效，整机吞吐被打穿 | **全局桶** |

两个维度的分工：

| 维度 | key | 作用 | 挡不住什么 |
| --- | --- | --- | --- |
| 按 IP | 客户端 IP | 隔离单个客户端，防误配/刷接口 | 换 IP 继续刷 |
| 全局 | 无（单桶） | 兜住整机吞吐 | 无法区分是谁在刷 |

单靠 IP 维度，攻击者换 100 个 IP 就能把额度放大 100 倍；单靠全局维度，一个客户端刷满全局桶就能把所有其他客户端挡在外面。**两层都要，且顺序必须是先 IP 后全局**。

## 2. 为什么选令牌桶

| 算法 | 代码量 | 突发流量 | 主要缺点 |
| --- | --- | --- | --- |
| 固定窗口计数 | ~10 行 | 不允许 | 边界双倍突刺（第 59s 打满 60 次，第 61s 又能打 60 次） |
| **令牌桶** | ~50 行 | 允许（受 `burst` 约束） | 需要维护每键状态 |
| 漏桶 | ~60 行 | 不允许，强制平滑 | 探测是人工/低频操作，平滑没有收益 |
| 滑动窗口 | ~80 行 | 允许 | 要存时间戳队列，内存与 GC 压力大 |

选令牌桶的理由：

1. **允许突发**：`burst = 20` 时，人手动连点 20 次不会被误伤；之后按 10/s 恢复。
2. **O(1)**：每次请求只做一次乘加，和调用频率无关。
3. **能给出 `Retry-After`**：剩余令牌数直接决定"还差多久"，不需要猜。

## 3. 数据结构

```
IP 层：  ConcurrentHashMap<String, TokenBucket>      每个 IP 一个桶，需要容量上限与回收
全局层： TokenBucket                               整个服务一个桶，用不到 Map

TokenBucket 的字段（两层共用同一份算法）：
    tokens            当前令牌数（double，允许小数）
    lastRefillMillis  上次补充时间
    lastAccessMillis  上次访问时间（仅 IP 层用于回收）
    capacity          桶容量 = burst
    refillPerMilli    每毫秒补充量 = qps / 1000
```

用 `ConcurrentHashMap` 而不是 `HashMap + 一把大锁`：不同 IP 之间本就没有共享状态，按 key 分段加锁（`ConcurrentHashMap` 内部就是 bin 级锁）能让并发请求并行判定。

全局层不需要 `Map`——只有一个桶，也就没有"建桶原子性"和"内存回收"的问题，直接持有一个 `TokenBucket` 即可。**复用同一个桶算法**是关键：两层对"补充、取整、`Retry-After`"的行为完全一致，不会出现"IP 层精确到秒、全局层精确到毫秒"这种不一致。

### 3.1 三个并发要点（IP 层）

**① 建桶必须原子**

```java
buckets.computeIfAbsent(clientIp, ip -> new TokenBucket(burst, qps, now));
```

不要用 `containsKey` + `put`：两个线程同时判断"不存在"，会各建一个桶，后写的覆盖先写的，**此前的计数整体丢失**，限流就此失效。

**② 扣额度用单桶锁**

```java
synchronized Decision tryAcquire(long nowMillis) { ... }
```

锁的对象是**一个 IP 的桶**。同一 IP 的并发请求本来就该串行扣额度（否则会超发）；不同 IP 走不同桶，无竞争。这里不需要 `AtomicReference` + CAS 重试那种写法——桶内逻辑有"补充 + 判断 + 扣减"三步，用锁表达的意图最清楚。

**③ 容量检查放在建桶时**

```java
TokenBucket bucket = buckets.computeIfAbsent(clientIp, ip -> {
    if (buckets.size() >= maxTrackedIps) {
        return null;          // 达到上限：不建桶，外层按"拒绝"处理
    }
    return new TokenBucket(...);
});
if (bucket == null) {
    return Decision.rejected(1);   // fail-closed
}
```

这是**内存保护**：1 万个 IP × 约 48 字节 ≈ 0.5MB，可接受；但没有上限时，用随机源 IP 扫描就能把堆撑爆。宁可拒绝新客户端，也不让 Map 无限增长。

## 4. 一次请求的判定

```
POST /api/v1/probe  {"host":...,"port":...}
      │
      ▼
RateLimitFilter（Order = HIGHEST_PRECEDENCE + 10）
      │
      ├─ enabled == false ────────────────► 直接放行（应急开关）
      │
      ├─ resolveClientIp()：remoteAddr
      │    （trust-forwarded-for=true 时才看 XFF 最左段）
      │
      ├─ ① IP 桶：ipLimiter.tryAcquire(ip)
      │    ├─ 每 clean-interval-requests（默认 1000）次请求顺带清理空闲桶
      │    ├─ computeIfAbsent 取/建桶
      │    └─ 桶内：refill → 判断 → 扣减 → 返回 Decision
      │    └─ 拒绝 ──► 429（scope=ip），**不再消耗全局令牌**
      │
      ├─ ② 全局桶：globalLimiter.tryAcquire()
      │    └─ 拒绝 ──► 429（scope=global）
      │
      ├─ 放行：写 X-RateLimit-*（剩余取两层最小值）→ chain.doFilter
      │
      └─ 拒绝：429 + Retry-After + X-RateLimit-Scope + problem+json，直接 return
                （不进入 Controller，不触发任何探测）
```

**顺序为什么必须是先 IP 后全局**：反过来的话，一个客户端刷满全局桶就能让所有其他客户端一起被拒，全局限流变成了放大器。先按 IP 判，单个客户端的刷量只消耗它自己的额度。

**为什么 IP 层被拒后不再扣全局令牌**：被拒的请求没有实际执行，不应该占用整机配额。

**为什么放在 Filter 而不是 Interceptor**：路径写错、参数非法的请求也应当消耗配额。放在 Interceptor 里，`port=abc` 这类请求根本到不了拦截器，等于开了一条免费刷接口的通道。

**为什么拒绝响应要自己写**：`@RestControllerAdvice` 只在 DispatcherServlet 内部生效，Filter 在它外面，抛异常不会被转成 `ProblemDetail`。

## 5. 参数与默认值

| 配置键 | 默认 | 含义 | 调优建议 |
| --- | --- | --- | --- |
| `probe.ratelimit.enabled` | `true` | 总开关 | 线上被误封时先关掉 |
| `probe.ratelimit.qps-per-ip` | `10` | 单个 IP 每秒补充的令牌数 | 按"单客户端合理使用频率"设，不是按服务总容量 |
| `probe.ratelimit.burst-per-ip` | `20` | 单 IP 桶容量 = 瞬时突发上限 | 取 `2 × qps`；`burst < qps` 也合法，只是突发窗口更短 |
| `probe.ratelimit.global-qps` | `200` | 全服务每秒允许的请求数（所有 IP 共享） | 取压测峰值的 70%，再结合 `max-inflight / p99` 互相校验 |
| `probe.ratelimit.global-burst` | `400` | 全局桶容量 = 整机瞬时突发上限 | 取 `2 × global-qps` |
| `probe.ratelimit.trust-forwarded-for` | `false` | 是否信任 `X-Forwarded-For` | 只有部署在可信代理后才可开启 |
| `probe.ratelimit.max-tracked-ips` | `10000` | 最多跟踪的 IP 数 | ≈ 0.5MB 内存 |
| `probe.ratelimit.idle-ttl` | `10m` | 空闲桶回收阈值 | 大于 `burst / qps` 即可，太短会导致额度被反复重置 |

### 5.1 几个数字的关系

- **稳态速率**由 `qps` 决定：长期看，一个 IP 每秒最多通过 `qps` 次，整机最多 `global-qps` 次。
- **瞬时能力**由 `burst` 决定：桶里最多攒 `burst` 个令牌。
- `burst` 不能小于 1；它与 `qps` 没有大小关系——`burst=3, qps=10` 完全合法，只是任何时候都只能突发 3 个，然后每 100ms 补 1 个。
- **两层要互相配平**：`global-qps` 应大于"预期并发客户端数 × `qps-per-ip`"的常态值，否则正常业务会被全局桶误伤；同时 `global-qps` 不能超过"单机吞吐上限"（`max-inflight / p99`），否则限流器放过了、后面的并发闸门也会拒。

### 5.2 默认值写在哪

配置类是不可变的 record，默认值由 `@DefaultValue` 声明在组件上：

```java
@ConfigurationProperties(prefix = "probe.ratelimit")
public record RateLimitProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("10") int qpsPerIp,
        @DefaultValue("20") int burstPerIp,
        @DefaultValue("false") boolean trustForwardedFor,
        @DefaultValue("10000") int maxTrackedIps,
        @DefaultValue("10m") Duration idleTtl) {
}
```

好处：`application.yaml` 里一项都不写也能启动；配置对象不可变，不会被运行期意外改掉；不必为 8 个字段手写 16 个 getter/setter（Lombok 只用在 `@Slf4j` 这类地方，不用于属性类）。

代价：`application.yaml` 与代码里的默认值会重复。保留两份是有意的——**配置文件是运维改参数的地方，`@DefaultValue` 只负责"缺省不炸"**。`RateLimitPropertiesTest` 用 `ApplicationContextRunner`（不加载 yaml）验证了默认值确实生效。

## 6. 拒绝时返回什么

按 IP 被拒（`scope=ip`）：

```
HTTP/1.1 429
X-RateLimit-Limit: 2
X-RateLimit-Remaining: 0
X-RateLimit-Scope: ip
Retry-After: 1
Content-Type: application/problem+json;charset=UTF-8

{"type":"about:blank","title":"Too Many Requests","status":429,
 "detail":"per-ip rate limit exceeded: 1 req/s per client, retry after 1s","scope":"ip"}
```

全局被拒（`scope=global`）：

```
HTTP/1.1 429
X-RateLimit-Remaining: 0
X-RateLimit-Scope: global
Retry-After: 1

{"type":"about:blank","title":"Too Many Requests","status":429,
 "detail":"global rate limit exceeded: 200 req/s for this service, retry after 1s","scope":"global"}
```

| 字段 | 作用 |
| --- | --- |
| `429` | 语义是"你太快"，与"我满了"（`503`）区分 |
| `Retry-After` | 秒级，向上取整且最小 1 秒；调用方应据此退避，而不是立即重试 |
| `X-RateLimit-Limit` | 单 IP 桶容量，即允许的突发次数 |
| `X-RateLimit-Remaining` | 放行时 = `min(IP 剩余, 全局剩余)`；拒绝时为 0 |
| `X-RateLimit-Scope` | 只出现在 429 上：`ip` 或 `global`，用来区分是哪一层拒的 |
| `problem+json` | 与项目其他错误响应保持同一格式（RFC 9457），额外带 `scope` 字段 |

**为什么 `remaining` 取最小值**：两层都可能先耗尽，客户端只看到其中一个数字时会误判"我还能发"，然后撞上更紧的那一层。取最小值是唯一不会误导的语义。

## 7. 边界与防护

| 问题 | 处理 |
| --- | --- |
| `X-Forwarded-For` 可伪造 | 默认不信任；开启后只取最左段（第一个代理写入的那个） |
| 系统校时回拨 | 补充前判 `elapsed > 0`，回拨时跳过补充，避免令牌凭空增加或长期不补 |
| 内存被扫描撑爆 | 跟踪 IP 数上限 + fail-closed |
| 空闲桶长期占用 | 满桶且空闲超过 `idle-ttl` 才回收 |
| 健康检查占配额 | **待办**：引入 actuator 后需排除 `/actuator/**`（当前实现会消耗令牌，实测时已暴露） |
| 多实例部署 | 每个实例独立计数，实际额度变成 `N × qps`；扩展点是换 Redis + Lua |

## 8. 内存回收

不引入定时线程，用"请求计数触发"：

```java
private void maybeEvictIdle(long now) {
    if (requestsSinceCleanup.incrementAndGet() % properties.cleanIntervalRequests() != 0) {
        return;
    }
    buckets.entrySet().removeIf(entry -> entry.getValue().isIdle(now, idleTtlMillis));
}
```

两个细节：

1. **判空必须是"先补充再判断"**。补充是惰性（只有请求到来时才计算），长期无请求的桶里 `tokens` 会停在旧值 0，若直接看 `tokens >= capacity` 就永远不会被判为空闲——桶永远删不掉。这是实现时被测试抓出来的一个真 bug。
2. **"满桶"才算空闲**。正在恢复中的桶（`tokens < capacity`）如果被删，重建后又是满桶，等于凭空给了一次突发额度，限流会被绕过。

## 9. 可观测性

| 手段 | 内容 |
| --- | --- |
| 日志 | 拒绝时 `WARN rate limited(ip|global): ip=..., path=..., retryAfter=...s`（不打印每个放行请求，避免日志淹没） |
| 响应头 | `X-RateLimit-*` 让客户端自己知道还剩多少 |
| 指标（待做，P2） | `ratelimit_rejected_total`、`ratelimit_tracked_ips`（`trackedIps()` 已提供） |

## 10. 测试

19 个用例，全部毫秒级：

| 类 | 用例 | 验证点 |
| --- | --- | --- |
| `IpRateLimiterTest`（8） | `allowsBurstThenRejects` | 突发 N 次后拒绝，`retryAfter ≥ 1` |
| | `refillsTokensAsTimePasses` | 100ms 补 1 个；长时间后截断在 `burst` |
| | `retryAfterRoundsUpToWholeSeconds` | 剩 0.3 个令牌 → `Retry-After = 1` |
| | `isolatesClientsByIp` | A 打满不影响 B |
| | `evictsOnlyIdleBuckets` | TTL 内不删；超时后删；靠 `isIdle` 的补充逻辑 |
| | `rejectsNewIpsWhenCapacityReached` | 达上限后新 IP 拒绝，已跟踪 IP 不受影响 |
| | `doesNotOverIssueUnderConcurrency` | 10 线程 × 50 次，放行数 ≤ `burst + qps × 耗时` |
| | `rejectsInvalidConfiguration` | `qps/burst/maxTracked` 非正数直接抛异常 |
| `GlobalRateLimiterTest`（4） | `allowsBurstThenRejects` | 全局桶突发 N 次后拒绝 |
| | `refillsTokensAsTimePasses` | 100ms 补 1 个令牌 |
| | `retryAfterRoundsUpToWholeSeconds` | 剩 0.3 个令牌 → `Retry-After = 1` |
| | `rejectsInvalidConfiguration` | `global-qps` / `global-burst` 非正数直接抛异常 |
| `RateLimitFilterTest`（5） | `allowsRequestsWithinBurst` | 200 + `X-RateLimit-*` |
| | `returns429ForPerIpLimit` | 429 + `Retry-After` + `X-RateLimit-Scope: ip` + `scope` 字段 |
| | `returns429ForGlobalLimitEvenWhenEachIpIsUnderItsOwnQuota` | 两个不同 IP 各打一次，全局桶只有 1 → 第二个 429 `scope=global` |
| | `isolatesClientsByIp` | 不同 `remoteAddr` 独立计数 |
| | `passesEverythingWhenDisabled` | `enabled=false` 全放行 |
| `RateLimitPropertiesTest`（2） | `appliesDefaultsWhenNothingIsConfigured` | 配置文件全空时 `@DefaultValue` 生效，限流器仍能装配 |
| | `bindsConfiguredValues` | 外部属性可覆盖全部 8 项（含 `Duration` 解析） |

时间相关的用例用 `support/MutableClock` 推进时间，**不用 `Thread.sleep`**：测试快、且不会因机器负载抖动而偶发失败。

```powershell
mvn test -Dgroups=stub        # 含限流的 19 个用例，约 0.5s
mvn test -Dtest=IpRateLimiterTest
mvn test -Dtest=GlobalRateLimiterTest
mvn test -Dtest=RateLimitFilterTest
mvn test -Dtest=RateLimitPropertiesTest
```

## 11. 手工验证

### 11.1 验证 IP 层

```powershell
mvn spring-boot:run --args="--probe.ratelimit.qps-per-ip=1 --probe.ratelimit.burst-per-ip=2"
```

```powershell
1..5 | ForEach-Object {
  curl.exe -s -o NUL -w "%{http_code} " "http://localhost:8080/api/v1/probe?host=127.0.0.1&port=1"
}
```

实测（2026-11-27）：

```
200 429 429 429 429

# 429 响应
HTTP/1.1 429
X-RateLimit-Limit: 2
X-RateLimit-Remaining: 0
X-RateLimit-Scope: ip
Retry-After: 1
{"type":"about:blank","title":"Too Many Requests","status":429,
 "detail":"per-ip rate limit exceeded: 1 req/s per client, retry after 1s","scope":"ip"}

# 等 3 秒后（桶容量 2，补满）
200 200 429
```

### 11.2 验证全局层

把 IP 额度放宽、只收紧全局桶，这样能确认拒绝来自全局层而不是 IP 层：

```powershell
mvn spring-boot:run --args="--probe.ratelimit.qps-per-ip=100 --probe.ratelimit.burst-per-ip=100 --probe.ratelimit.global-qps=1 --probe.ratelimit.global-burst=2"
```

```
第 1 次: HTTP/1.1 200
第 2 次: HTTP/1.1 200
第 3 次: HTTP/1.1 429  X-RateLimit-Scope: global
第 4 次: HTTP/1.1 429  X-RateLimit-Scope: global

{"type":"about:blank","title":"Too Many Requests","status":429,
 "detail":"global rate limit exceeded: 1 req/s for this service, retry after 1s","scope":"global"}

# 等 3 秒后（全局桶容量 2，补满）
200 200 429
```

> 时间参数（idle-ttl、Retry-After、排队上限）的一览表见 [timeout.md](timeout.md)。

## 12. L2：全局在途探测数（503）

### 12.1 为什么 L1 不够

```
平均并发 = 到达速率 × 单次耗时
```

5 个客户端各 10 QPS = 50 请求/秒；单次探测卡 8 秒 → **400 个并发 socket**。L1 全程一个都没拦，但 fd 早就爆了。

| | L1（已实现） | L2（本节） |
| --- | --- | --- |
| 限制什么 | 频率（每秒多少次） | 在途数量（同时多少个） |
| 位置 | Filter（MVC 之前） | `ProbeService`（探测执行前） |
| 拒绝 | `429` + `Retry-After` | `503` + `Retry-After` |
| 调用方动作 | 退避重试 | 换实例 / 稍后重试 |

### 12.2 实现

```java
public ProbeResult probe(ProbeTarget target, Duration timeout) {
    int waitMillis = properties.limits().maxWaitMillis();          // 0 = 不排队
    // fair=true + 定时获取：有许可立刻拿到，等满仍没有才拒绝
    if (!inflight.tryAcquire(waitMillis, TimeUnit.MILLISECONDS)) {
        log.warn("rejected after queueing: waited {}ms", waitedMillis);
        throw new ServerBusyException(maxInflight, waitedMillis, false);
    }
    try {
        return probe.probe(target, timeout);
    } finally {
        inflight.release();                       // 漏一次就永久少一个许可
    }
}
```

为什么要留一个**有上界**的排队窗口：并发满往往只是瞬时抖动（几个慢目标同时占着许可），
直接 503 会把可用容量浪费掉；但无界排队等于把"快速失败"换成"请求堆积"，
所以上限由 `probe.limits.max-wait-millis` 控制（默认 200ms），且与连接超时解耦——
`timeoutMs` 仍然只表示连接超时；排队时长只进服务端日志，不改变返回值和响应头。
```

三个决定：

1. **`Semaphore` 而非线程池**：线程池要靠"有界队列 + 拒绝策略"才等于限并发，而排队会吃掉调用方的时间预算（排 3 秒再连 2 秒 = 等了 5 秒）；
2. **`fair = true`**：探测是长任务，非公平模式下短请求不断插队会让长请求饿死；
3. **`release()` 必须在 `finally`**：异常路径漏释放，跑几天服务会把自己锁死。

### 12.3 参数配平

```
max-inflight = 64  →  吞吐 ≈ 64 / 2s = 32 探测/秒
```

与 L1 的关系：单 IP 上限 10/s，全局 200/s，但 L2 只能消化 32/s——**如果 L1 放进来 200/s，L2 就会大量 503**。两者要一起调，经验公式：

```
max-inflight ≥ 常态 QPS × p99 单次耗时
```

另需满足 `max-inflight ≤ fd 预算` 且**远小于** Tomcat 线程数（默认 200），否则慢请求会把容器线程一起拖住。

### 12.4 503 响应

```
HTTP/1.1 503
Retry-After: 1
Content-Type: application/problem+json

{"detail":"server busy: 1 concurrent probes in flight, retry later",
 "status":503,"title":"Service Unavailable"}
```

与 `429` 的区分是刻意的：`429` 表示"你太快"，调用方应退避；`503` 表示"我满了"，可以换实例或稍后重试。

### 12.5 测试

| 用例 | 手法 | 断言 |
| --- | --- | --- |
| `rejectsImmediatelyWhenAllPermitsAreInUse` | 用 `CountDownLatch` 卡住一个探测 | 第二个请求抛 `ServerBusyException`，且耗时 < 200ms（不排队） |
| `allowsUpToMaxInflightConcurrently` | 许可数 2，占满 2 个 | 第三个被拒；释放后许可恢复 |
| `releasesPermitWhenProbeThrows` | 桩探针抛异常 | `availablePermits()` 回到初值 |
| `releasesPermitAfterSuccessfulProbe` | 正常探测两次 | 许可全部归还 |
| `rejectsInvalidMaxInflight` | `maxInflight = 0` | 构造期抛异常 |
| `ProbeControllerContractTest.returns503WithRetryAfterWhenServerIsBusy` | 占满许可后打 HTTP | `503` + `Retry-After: 1` + problem+json |

### 12.6 手工验证

```powershell
mvn spring-boot:run --args="--probe.limits.max-inflight=1"
```

先发一个会阻塞 3 秒的探测（测试网段地址），500ms 后发第二个：

```
--- 第二个请求 ---
HTTP/1.1 503
Retry-After: 1
{"detail":"server busy: 1 concurrent probes in flight, retry later","status":503,"title":"Service Unavailable"}

--- 慢请求结束后再打一次 ---
200
```
## 13. 代码地图

| 文件 | 行数 | 职责 |
| --- | --- | --- |
| `ratelimit/Decision.java` | 16 | 判定结果（`allowed` / `remaining` / `retryAfterSeconds`） |
| `ratelimit/TokenBucket.java` | 52 | 令牌桶算法：补充、扣减、空闲判定 |
| `ratelimit/IpRateLimiter.java` | 67 | `@Component`；`ConcurrentHashMap` 管理、容量上限、空闲回收 |
| `ratelimit/GlobalRateLimiter.java` | 28 | `@Component`；全局单桶（整机吞吐上限） |
| `config/RateLimitProperties.java` | 58 | 配置绑定 + 参数校验（record + `@DefaultValue`，不可变） |
| `ratelimit/RateLimitFilter.java` | 117 | HTTP 边界：先 IP 后全局、写 429 |
| `service/ProbeService.java` | 59 | 并发闸门（`Semaphore(64, fair)`）+ 503 |
| `service/ServerBusyException.java` | 12 | 闸门拒绝异常 |
| `config/ProbeProperties.java` | 74 | `probe.*` 配置（含 `limits.max-inflight`） |
| `test/.../IpRateLimiterTest.java` | 152 | 算法与并发用例 |
| `test/.../GlobalRateLimiterTest.java` | 66 | 全局桶用例 |
| `test/.../ProbeServiceTest.java` | 130 | 并发闸门用例 |
| `test/.../RateLimitFilterTest.java` | 130 | 过滤器接入用例（含全局兜底） |
| `test/.../RateLimitPropertiesTest.java` | 60 | 默认值生效与属性覆盖（`ApplicationContextRunner`） |
| `test/.../support/MutableClock.java` | 33 | 可推进的测试时钟 |

## 14. 已知限制

1. **单机内存态**：多实例部署时额度不共享（`N × qps`，全局桶也变成每实例一份），需要 Redis + Lua 才能做集群限流。
2. **按 IP 而非用户**：无鉴权体系，NAT 后多个真实用户共享一个出口 IP，会互相影响额度。
3. **健康检查未被豁免**：`/actuator/**`（尚未引入）会消耗配额，实测中就遇到了。
4. **不做按接口区分**：当前只有一个接口，将来接口变多可能需要按路径配置不同速率。
5. **不做目标级保护**：同一目标被反复探测属于 L3（冷却窗口），不在本文范围。
6. **在途闸门是进程内计数**：多实例部署时整机上限定变成"每实例 `max-inflight`"，真正的全局容量要由接入层或共享存储承担。

---

## 附：为什么不用现成的限流库

Guava `RateLimiter`、Bucket4j、Resilience4j 都能做这件事。不引入的原因：

- 题目明确要求"不要使用第三方封装好的探测组件"，虽然限流不在此列，但整套实现只依赖 JDK + Spring 更容易解释清楚每个数字的来源；
- 30 行核心算法 + 一个 `ConcurrentHashMap`，比引入一个库再加配置更透明；
- 面试官问"你的令牌桶怎么处理时间回拨/内存泄漏"时，有代码可讲。
