# 时间设置：超时、排队、预算、退避

> 一页说清"这个服务的时间参数分别管什么、默认多少、最坏会等多久"。
> 所有数字都与代码和 `application.yaml` 一致，有单测守着（见第 8 节）。

---

## 1. 全部时间参数

| # | 配置键 | 默认 | 作用位置 | 管什么 | 越界时怎么办 |
| --- | --- | --- | --- | --- | --- |
| 1 | `probe.default-timeout-ms` | `2000` | `ProbeTimeouts.resolve` | 请求没传 `timeoutMs` 时用的**连接超时** | — |
| 2 | `probe.max-timeout-ms` | `10000` | `ProbeTimeouts.resolve` | 调用方允许传的**连接超时上限** | 超过 → 截断到 10000（不报错） |
| 3 | `probe.engine.min-timeout-ms` | `1` | `TcpProbeImpl.toTimeoutMillis` | 引擎的**防御下限** | 小于 → 按 1ms（避免 `connect(timeout=0)` = 无限等） |
| 4 | `probe.engine.max-timeout-ms` | `60000` | `TcpProbeImpl.toTimeoutMillis` | 引擎的**防御上限** | 超过 → 截断 |
| 5 | `probe.limits.max-wait-millis` | `200` | `ProbeServiceImpl.probe` | 并发满时**排队上限** | 等满 → `503` |
| 6 | `probe.limits.request-deadline` | `10s` | `ProbeBatchServiceImpl.probeAll` | 批量请求的**总预算** | 超出 → 剩余目标标 `SKIPPED` |
| 7 | `probe.ratelimit.idle-ttl` | `10m` | `IpRateLimiter` | 满桶且空闲多久后回收该 IP 的桶 | — |

两个**派生**的时间值，不配置但会出现在响应里：

| 值 | 来源 | 算法 |
| --- | --- | --- |
| `Retry-After`（429） | `TokenBucket` | 补满 1 个令牌所需毫秒 → 向上取整到秒，最小 1。qps=10 时 = `100ms → 1s` |
| `Retry-After`（503） | `ApiExceptionHandler` | 固定 `1` 秒 |
| 排队时长 | `ProbeServiceImpl` 日志 | 实际排队毫秒，只写服务端日志（`rejected after queueing: waited 255ms`） |
| `latencyMs` | `TcpProbeImpl` | 连接本身的耗时（**不含** DNS 失败前的解析？见 5.1） |

---

## 2. 一次请求的时间轴（单次探测）

```
t0 ──► 到 Filter ──► 到 Controller ──► 排队 ──► 连接 ──► 返回
        │              │                │          │
        │              │                │          └─ ≤ timeoutMs（默认 2000，上限 10000）
        │              │                └─ ≤ max-wait-millis（默认 200）
        │              └─ 参数校验：非法直接 400，不消耗排队时间
        └─ L1 限流（不等待）：超限立即 429 + Retry-After
```

**单次请求总耗时上界**：

```
queue(≤200ms) + connect(≤10000ms) ≈ 10.2s
```

注意 `timeoutMs` 只管"连接"，**不含排队**：总耗时可能是 `排队 + 连接`。这是刻意的——
如果 `timeoutMs` 把排队也算进去，那"连接超时"这个词就失效了。
排队时长不对外暴露（响应头/响应体都没有），只在服务端日志里能看到。

---

## 3. 三层夹取：谁覆盖谁

`timeoutMs` 从 HTTP 进来，要经过三道处理，顺序不能乱：

```
调用方传的 timeoutMs
  │
  ├─ ① ProbeTimeouts.resolve（HTTP 层规则）
  │     null        → 2000
  │     <= 0        → 400（非法输入，直接拒绝）
  │     > 10000     → 10000（截断，不报错）
  │
  ├─ ② ProbeBatchServiceImpl（仅批量）
  │     min(上面得到的值, 距离 request-deadline 的剩余时间)
  │     预算已耗尽 → 直接 SKIPPED，连 connect 都不做
  │
  └─ ③ TcpProbeImpl.toTimeoutMillis（引擎防御）
        < 1ms      → 1ms
        > 60000ms  → 60000ms
```

为什么 ③ 看起来"用不上"（② 已经把值压到 ≤10s）还要留：批量调度会算
`min(timeout, deadline - now)`，当预算只剩 0.4ms 时这个值会小到没有意义，极端情况下还可能算出 0 或负数，
而 `Socket.connect(timeout=0)` 的含义是**无限等待**——防御层必须存在，哪怕正常路径永远走不到。

---

## 4. 最坏耗时怎么算

| 场景 | 上界 | 怎么保证的 |
| --- | --- | --- |
| 单次成功/失败 | `200ms + 10s ≈ 10.2s` | 排队上限 + `max-timeout-ms` 截断 |
| 单次被限流 | 立即返回 | L1 在 Filter 里，不排队 |
| 单次并发满 | `max-wait(200ms)` 后返回 503 | `Semaphore.tryAcquire(200ms)` |
| 批量（任意目标数） | `request-deadline = 10s` | 每个目标 `min(timeout, 剩余预算)` + 外层 `future.get(remaining)` 到点取消 |
| 批量中单个目标 | ≤ 批内等待 + 自身预算 | 批内信号量 `tryAcquire(remaining)` |

**验算批量**：20 个目标、逐批并发 8、deadline 10s。即使每个目标都想连 10s，
到 `deadline` 时 `await` 会 `cancel(true)`，未完成的目标标 `SKIPPED`——接口不会挂 20×10s。

---

## 5. 时钟：用什么、为什么

| 用途 | 用的东西 | 原因 |
| --- | --- | --- |
| `latencyMs`、排队时长、批量预算 | `System.nanoTime()` | 单调递增，不受 NTP 校时回拨影响；`currentTimeMillis` 回拨会算出负数耗时 |
| 令牌桶补充/回收 | `Clock` bean（`ClockConfig` 提供 `Clock.systemUTC()`） | 需要可注入；生产用系统时钟，测试用 `MutableClock` 推进时间 |
| 测试 | `support/MutableClock` | 直接 `clock.advance(...)`，不用 `Thread.sleep`（否则 10 分钟 TTL 的用例没法跑） |

### 5.1 `latencyMs` 到底包含什么

```
probe():
  startedAt = nanoTime()          ← 计时从这里开始
  DNS 解析（getAllByName）
  循环每个 IP：connect(startedAt2)  ← 每个 IP 单独再计时一次
  返回 ProbeResult(latencyMs)
```

- **DNS 失败**：`latencyMs` = 从进入到 DNS 失败的时间；
- **连接成功/失败**：`latencyMs` = 该 IP 的 connect 耗时（不含前面的 DNS 解析）；
- **多 IP 回退**：只报最后一个尝试结果，不累加。

---

## 6. 调参建议

| 场景 | 建议值 | 理由 |
| --- | --- | --- |
| 内网 / 同机房探测 | `default-timeout-ms: 500`, `max: 2000` | 内网 RTT 亚毫秒级，2s 已经非常宽松 |
| 公网探测（默认） | `default: 2000`, `max: 10000` | 跨国链路偶发 1~3s，给足余量 |
| 高并发保护 | `max-inflight: 64`, `max-wait-millis: 100` | 排队是为了吸收抖动，不是做队列；超过 200ms 的等待收益很低 |
| 批量接口给前端用 | `request-deadline: 5s` | 浏览器/网关通常 5~10s 就会断 |

**排队时间的取值公式**：`max-wait-millis ≈ min(200, 单次探测 p99)`。
远大于 p99 没有意义（等得到早就等到了），但也不能超过调用方自己的超时——否则调用方已经断开，我们还在排队。

---

## 7. 五个容易混的点

1. **`timeoutMs` 不含排队**。总耗时 = `排队 + latencyMs + 固定开销`；排队时长只在服务端日志里。
2. **`latencyMs` 不含排队，也不含 DNS（连接成功时）**。它只描述"这一个 IP 的 connect"。
3. **两个 `max-timeout-ms` 不是一回事**：顶层 `probe.max-timeout-ms`（10000）是**接口契约上限**；
   `probe.engine.max-timeout-ms`（60000）是**引擎自保**。HTTP 调用方永远碰不到 60000。
4. **`request-deadline` 是整批共享的，不是每个目标 10s**。20 个目标共用 10 秒。
5. **批量里排队不会突破 deadline**：目标在等全局许可时被 `cancel(true)` 中断，
   `ServerBusyException.interrupted() = true`，结果标 `SKIPPED`（有单测守着）。

---

## 8. 守护这些数字的测试

| 用例 | 守的是什么 |
| --- | --- |
| `ProbePropertiesTest.appliesDocumentedDefaults` | 1~6 号参数的默认值就是本文写的数字 |
| `ProbePropertiesTest.rejectsInvalidTimeouts` | `max < default`、`max-wait < 0` 启动即失败 |
| `ProbeServiceTest.waitsForTheConfiguredBudgetThenRejects` | 排队上限真的生效（等满才 503） |
| `ProbeServiceTest.doesNotQueueWhenWaitBudgetIsZero` | `max-wait-millis=0` 回到"立即失败" |
| `ProbeServiceTest.succeedsWhenAPermitIsFreedWithinTheWaitBudget` | 预算内拿到许可就成功（按耗时判断，而不是看返回值） |
| `ProbeServiceTest.restoresInterruptFlagWhenWaitingIsInterrupted` | 批量 `cancel(true)` 时中断不丢 |
| `TcpProbeImplRealTest.treatsNonPositiveTimeoutAsMinimalInsteadOfHanging` | 0 超时被夹到 1ms，不会无限等待 |
| `RateLimitPropertiesTest` | 限流侧的 `idle-ttl`、`clean-interval-requests` 默认值 |

---

## 9. 相关文档

- 字段与状态码：[data-model.md](data-model.md)
- 两层限流与 `Retry-After` 推导：[rate-limit.md](rate-limit.md)
- 批量调度与 `SKIPPED` 的语义：[implementation.md](implementation.md) 第 4 节
