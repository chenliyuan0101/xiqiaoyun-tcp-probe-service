# 数据结构说明（数据契约）

> 适用范围：`domain/`（领域对象）、`dto/`（HTTP 契约）、以及错误响应与配置项。
> 相关文档：[implementation.md](implementation.md) ｜ [rate-limit.md](rate-limit.md)
> 代码位置：`src/main/java/com/yueyou/probe/{domain,dto}/`

> **权威来源**：字段的类型、单位、可空性、校验约束以代码里的 Javadoc（`@param`）为准——
> 它与实现同源、不会漂移；本文档负责跨接口的矩阵、报文样例、状态码语义与兼容性规则
> 这些**无法**写在单个类的注释里内容。两边冲突时，以代码为准并修正本文档。

---

## 0. 三层数据，三种职责

```
HTTP 报文（dto/）  ←→  领域对象（domain/）  ←  配置（@ConfigurationProperties）
   JSON 字段名            业务语义与不变量           运维可调参数
```

| 层 | 位置 | 变更原因 | 允许依赖 |
| --- | --- | --- | --- |
| HTTP 契约 | `dto/` | 接口对外形态变化 | Jackson（序列化） |
| 领域对象 | `domain/` | 业务规则变化 | 纯 JDK，不含框架注解 |
| 配置 | `ratelimit/`、`service/` 的 Properties record | 运维调参 | Spring Boot 绑定 |

**为什么分成两层**：同一个概念在两层的字段往往不同。例如领域里是 `ProbeResult.target.host`，
线上是扁平的 `host`；领域要保留 `raw host`（可为空、待校验），线上只出现归一化后的值。
合并就会让"校验规则"和"接口兼容性"互相绑架。

---

## 1. 领域对象

### 1.1 `ProbeTarget`（探测目标）

```java
public record ProbeTarget(String host, int port)
```

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `host` | `String` | 非空、长度 ≤ 253、字符集 `[A-Za-z0-9._:-\[\]]` | 构造时 `trim`；`[::1]` → `::1` |
| `port` | `int` | 1 – 65535 | 越界抛 `IllegalArgumentException` |

**不变量**：能构造出 `ProbeTarget` 的对象一定是合法目标。因此引擎内部不需要再校验，
`ProbeController`、`BatchProbeController` 也不用各写一套规则——单一事实来源。

字符集白名单顺带挡住了 `baidu.com; rm -rf /` 这类输入（本服务不执行 shell，属于纵深防御）。

### 1.2 `ProbeStatus`（结果状态，7 种）

| 值 | 含义 | 由谁产生 |
| --- | --- | --- |
| `CONNECTED` | 三次握手成功 | 引擎 |
| `REFUSED` | 端口未监听 / 防火墙 REJECT | 引擎 |
| `TIMEOUT` | 超时内未完成握手 | 引擎 |
| `UNREACHABLE` | 无路由、网络不可达、连接被重置 | 引擎 |
| `DNS_FAILURE` | 主机名解析失败 | 引擎 |
| `INVALID_TARGET` | 解析结果为空 / 被安全策略拒绝 | 引擎 |
| `SKIPPED` | 本次没执行（预算耗尽 / 服务繁忙 / 中断） | 批量调度 |

**约定**：探测"不通"是正常业务结果，不是异常。HTTP 层只在"请求本身不合法"时返回 4xx。

### 1.3 `ProbeResult`（一次探测的完整结果）

```java
public record ProbeResult(ProbeTarget target, ProbeStatus status,
                          long latencyMs, String resolvedIp, String error)
```

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `target` | `ProbeTarget` | 非空 | 探测目标（嵌套对象，线上会摊平） |
| `status` | `ProbeStatus` | 非空 | 结果状态 |
| `latencyMs` | `long` | ≥ 0 | 本次耗时；`SKIPPED` 时为 0 |
| `resolvedIp` | `String` \| null | — | 实际尝试连接的 IP；DNS 失败/未执行时为 null |
| `error` | `String` \| null | — | 失败原因；成功时为 null |

**不变量**（由工厂方法保证）：

- `connected(target, latencyMs, resolvedIp)` → 状态必为 `CONNECTED` 且 `error == null`；
- `failed(...)` 传入 `CONNECTED` 会直接抛异常，避免"状态是通的但带错误信息"这种自相矛盾的结果；
- `latencyMs < 0` 构造即失败。

---

## 2. 单次探测契约

### 2.1 请求

```
POST /api/v1/probe
Content-Type: application/json
```

```json
{"host": "www.baidu.com", "port": 443, "timeoutMs": 2000}
```

| 字段 | 类型 | 必填 | 默认 | 校验 |
| --- | --- | --- | --- | --- |
| `host` | string | 是 | — | 同 `ProbeTarget.host` 规则 |
| `port` | int | 是 | — | 1–65535；缺省 → `port is required`；类型不符 → 400 |
| `timeoutMs` | int | 否 | 2000 | > 0；> 10000 时截断为 10000 |

请求体绑定为 `dto/ProbeRequest`（`@RequestBody`），再由它的 `toTarget()` 转成领域对象：

```java
public record ProbeRequest(String host, Integer port, Integer timeoutMs) {
    public ProbeTarget toTarget() { ... }   // 校验在这里发生，异常 → 400
}
```

超时规则不写在 Controller 里，而是由 `service/ProbeTimeouts` 统一解析（单次与批量共用），
配置键是 `probe.default-timeout-ms` / `probe.max-timeout-ms`。

### 2.2 响应 `200 OK`

```json
{
  "host": "www.baidu.com",
  "port": 443,
  "status": "CONNECTED",
  "latencyMs": 16,
  "resolvedIp": "36.152.44.93",
  "error": null
}
```

| 字段 | 类型 | 可空 | 说明 |
| --- | --- | --- | --- |
| `host` | string | 否 | 归一化后的主机 |
| `port` | int | 否 | 端口 |
| `status` | enum string | 否 | 7 种取值之一，**判断连通只看它** |
| `latencyMs` | long | 否 | 耗时（含 DNS 与连接尝试） |
| `resolvedIp` | string | 是 | 实际连接的 IP |
| `error` | string | 是 | 失败原因描述 |

> 没有 `connected` 布尔字段：它与 `status == CONNECTED` 等价，属于重复表达。
> 同一语义只留一个来源，避免两个字段不一致时调用方无从判断。

---

## 3. 批量探测契约

### 3.1 请求

```
POST /api/v1/probes
Content-Type: application/json
```

```json
{
  "targets": [
    {"host": "www.baidu.com", "port": 443},
    {"host": "127.0.0.1", "port": 22},
    {"host": "10.0.0.1", "port": 3306},
    {"host": "example.com", "port": 8080}
  ],
  "timeoutMs": 1500,
  "concurrency": 4
}
```

响应（4 个目标全部返回，顺序与请求一致）：

```json
{"connected":2,"skipped":0,"durationMs":1512,"results":[
  {"host":"www.baidu.com","port":443,"status":"CONNECTED","latencyMs":13,"resolvedIp":"36.152.44.132","error":null},
  {"host":"127.0.0.1","port":22,"status":"REFUSED","latencyMs":3,"resolvedIp":"127.0.0.1","error":"Connection refused: getsockopt"},
  {"host":"10.0.0.1","port":3306,"status":"TIMEOUT","latencyMs":1505,"resolvedIp":"10.0.0.1","error":"connect timed out after 1500ms"},
  {"host":"example.com","port":8080,"status":"CONNECTED","latencyMs":205,"resolvedIp":"172.66.147.243","error":null}
]}
```

| 字段 | 类型 | 必填 | 默认 | 校验 |
| --- | --- | --- | --- | --- |
| `targets` | array | 是 | — | 1–20 个（`probe.limits.max-targets-per-request`），元素非 null |
| `targets[].host` | string | 是 | — | 同单次 `host` |
| `targets[].port` | int | 是 | — | 1–65535 |
| `timeoutMs` | int | 否 | 2000 | > 0；> 10000 截断 |
| `concurrency` | int | 否 | 8 | > 0；实际取 `min(请求值, 目标数, 20)` |

空数组、超过 20 个、`timeoutMs ≤ 0`、JSON 语法错误 → 全部 `400`（`problem+json`）。

### 3.2 响应 `200 OK`

```json
{
  "connected": 1,
  "skipped": 0,
  "durationMs": 23,
  "results": [
    {"host":"www.baidu.com","port":443,"status":"CONNECTED","latencyMs":14,
     "resolvedIp":"36.152.44.93","error":null},
    {"host":"127.0.0.1","port":1,"status":"REFUSED","latencyMs":0,
     "resolvedIp":"127.0.0.1","error":"Connection refused: getsockopt"}
  ]
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `connected` | int | `CONNECTED` 的目标数 → 判断"是否全部可达" |
| `skipped` | int | `SKIPPED` 的目标数 → 判断"有没有漏测" |
| `durationMs` | long | 整批耗时 |
| `results` | array | 元素结构与单次响应**完全同构**；**顺序与 `targets` 一一对应** |

**为什么没有 `requested`**：它就是 `results.size()`，重复计数。
**为什么不把 `targets` 回显**：`results[i]` 已带 `host`/`port`，回显会让报文翻倍。

---

## 4. 错误响应

统一 RFC 9457 `ProblemDetail`，`Content-Type: application/problem+json`。

### 4.1 结构

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `type` | string | 固定 `about:blank` |
| `title` | string | `Bad Request` / `Too Many Requests` / `Service Unavailable` |
| `status` | int | 与 HTTP 状态码一致 |
| `detail` | string | 人类可读的具体原因 |
| `scope` | string | **仅 429 有**：`ip` 或 `global`，标识被哪一层限流拒绝 |

### 4.2 状态码与语义

| 状态码 | 触发 | 示例 `detail` | 调用方该做什么 |
| --- | --- | --- | --- |
| `200` | 探测成功，或探测失败（业务结果） | — | 看 `status` 字段 |
| `400` | 参数/请求体非法 | `port must be in range 1..65535 but was 70000` | 修正请求 |
| `405` | 方法不允许（如对 `/api/v1/probe` 发 GET） | Spring 默认响应 | 改用 POST |
| `429` | 频率超限（IP 或全局） | `per-ip rate limit exceeded: 10 req/s per client, retry after 1s` | 按 `Retry-After` 退避 |
| `503` | 排队等满 `max-wait-millis` 仍无执行许可 | `server busy: 64 concurrent probes in flight, retry later` | 换实例 / 稍后重试 |

### 4.3 示例

```json
{"detail":"port must be in range 1..65535 but was 70000","status":400,"title":"Bad Request"}
```

```json
{"type":"about:blank","title":"Too Many Requests","status":429,
 "detail":"per-ip rate limit exceeded: 10 req/s per client, retry after 1s","scope":"ip"}
```

```json
{"detail":"server busy: 64 concurrent probes in flight, retry later",
 "status":503,"title":"Service Unavailable","maxInflight":64}
```

`429` 额外带响应头：`Retry-After`、`X-RateLimit-Limit`、`X-RateLimit-Remaining`、`X-RateLimit-Scope`。
`503` 额外带 `Retry-After: 1`，响应体里还有 `maxInflight`。

排队等了多久**不对外暴露**（响应头和响应体都没有）：调用方能做的动作只有"换实例 / 按 `Retry-After` 退避"，
具体排队时长由服务端日志记录（`rejected after queueing: waited 255ms`）。
`200` 响应同理——`latencyMs` 只表示连接本身的耗时，不含排队。

---

## 5. DTO ↔ 领域对象映射

| 线上字段 | 领域来源 | 转换 |
| --- | --- | --- |
| `host` | `result.target().host()` | 直接取（已是归一化值） |
| `port` | `result.target().port()` | 直接取 |
| `status` | `result.status()` | 枚举名，Jackson 默认输出大写字符串 |
| `latencyMs` | `result.latencyMs()` | 直接取 |
| `resolvedIp` | `result.resolvedIp()` | 可空 |
| `error` | `result.error()` | 可空 |

反方向（请求 → 领域）：

| 线上字段 | 中间模型 | 转换 |
| --- | --- | --- |
| 查询参数 `host` / `port` | `ProbeRequest` | `@ModelAttribute` 绑定 → `toTarget()` 构造 `ProbeTarget`（**构造即校验**，非法 → 400） |
| 请求体 `targets[]` | `BatchProbeRequest` | 逐个 `new ProbeTarget(...)` |
| `timeoutMs` | 两个 Request 模型 | `ProbeTimeouts.resolve(...)`：缺省 2000、上限 10000、`≤0` 拒绝 |
| `concurrency` | `BatchProbeRequest` | `min(值, targets.size(), 20)`，缺省 8 |

`connected` / `skipped` 是**派生字段**，由 `BatchProbeResponse.of(...)` 统计，不来自领域对象。

---

## 6. 字段命名与取值约定

| 约定 | 说明 |
| --- | --- |
| 时间单位后缀 | 一律带 `Ms`：`latencyMs`、`durationMs`、`timeoutMs` |
| 失败原因 | 一律叫 `error`（不再出现 `message` / `reason`） |
| 枚举 | 大写蛇形，序列化为字符串，不输出序号 |
| 空值 | 保留字段并输出 `null`，不做 `NON_NULL` 省略——字段集合稳定，客户端不用判空字段是否存在 |
| 缺失 vs 0 | `resolvedIp=null` 表示"没解析出来"，`latencyMs=0` 表示"没执行/瞬时"；两者语义不同，不要混用 |
| 字段顺序 | 与本文档一致（不影响解析，只影响肉眼比对与快照测试） |

---

## 7. 兼容性规则

| 变更 | 是否兼容 | 说明 |
| --- | --- | --- |
| 新增枚举值 | ⚠️ 半兼容 | 老客户端可能不认识新值；本次加 `SKIPPED` 已同步文档与测试 |
| 新增响应字段 | ✅ 兼容 | 客户端忽略未知字段 |
| 删除/重命名字段 | ❌ 破坏性 | 本次删 `connected`、`requested` 属于此类，需同步所有调用方 |
| 收窄校验（如上限 20 → 10） | ❌ 破坏性 | 原来合法的请求会变 400 |
| HTTP 方法变更（GET → POST） | ❌ 破坏性 | 老客户端会收到 405；本次单次接口已如此调整 |
| 放宽校验 | ✅ 兼容 | — |

---

## 8. 相关配置项（数据侧）

| 配置键 | 默认 | 影响的数据 |
| --- | --- | --- |
| `probe.default-timeout-ms` | 2000 | `timeoutMs` 缺省值 |
| `probe.max-timeout-ms` | 10000 | `timeoutMs` 截断上限 |
| `probe.limits.max-targets-per-request` | 20 | `targets` 数量上限 |
| `probe.limits.max-inflight` | 64 | `503` 的触发阈值 |
| `probe.limits.max-wait-millis` | 200 | 并发满时排队上限；`0` = 不排队（立刻 503） |
| `probe.limits.default-concurrency` | 8 | `concurrency` 缺省值 |
| `probe.limits.request-deadline` | 10s | 批量总预算，超出标 `SKIPPED` |
| `probe.ratelimit.qps-per-ip` / `burst-per-ip` | 10 / 20 | `429(scope=ip)` 的触发阈值 |
| `probe.ratelimit.global-qps` / `global-burst` | 200 / 400 | `429(scope=global)` 的触发阈值 |

> 所有时间类参数（超时、排队、批量预算、退避、时钟选择）的完整说明见 [timeout.md](timeout.md)。

---

## 9. 变更记录

| 日期 | 变更 | 原因 |
| --- | --- | --- |
| 2026-11-27 | 单次响应删除 `connected` | 与 `status == CONNECTED` 重复，同一语义只留一个来源 |
| 2026-11-27 | 批量响应删除 `requested`，新增 `skipped` | `requested` 等于 `results.size()`；`skipped` 补上"有没有漏测"的汇总维度 |
| 2026-11-27 | `ProbeStatus` 新增 `SKIPPED` | 批量场景需要表达"这一条没执行" |
| 2026-11-27 | 新增 scope（仅 429） | 区分 IP 层与全局层限流，便于调用方定位 |
| 2026-11-27 | 单次接口 GET /api/v1/probe → POST /api/v1/probe，参数从 query 改为 JSON body | 与批量接口统一请求结构；body 比 URL 更容易扩展字段 |
