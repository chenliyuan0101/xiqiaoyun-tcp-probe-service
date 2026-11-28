# 当前实现说明

> 更新时间：2026-11-27
> 对应题目：`docs/犀思云-试题.pdf`（简易 TCP 连接探测服务）
> 规划文档：[plan.md](plan.md) ｜ 本文只讲「已经做成了什么、为什么这么做」

---

## 1. 一句话现状

**单目标 TCP 连通性探测已经端到端可用**：一个 HTTP 接口进来，自研的 socket 探测引擎出去，返回「通 / 不通 / 为什么不通 / 耗时多久」。批量探测、限流、任务存储尚未开始。

| 能力 | 状态 | 说明 |
| --- | --- | --- |
| 自研 TCP 探测（无第三方探测库） | ✅ 完成 | JDK `Socket`，DNS 与连接分离，多 IP 回退 |
| 结果语义化（7 种状态） | ✅ 完成 | 区分「端口没开」「网络不通」「未执行」 |
| HTTP 接口 | ✅ 完成 | `POST /api/v1/probe`（单目标）、`POST /api/v1/probes`（批量），均为 JSON body |
| 参数校验与错误响应 | ✅ 完成 | RFC 9457 `ProblemDetail` |
| 测试（真实 + 虚拟 + 端到端） | ✅ 76 个用例 | 见第 7 节 |
| 批量探测 | ✅ 完成 | `POST /api/v1/probes`：虚拟线程并发、批内并发闸门、请求级预算、结果保序 |
| 限流（L1：IP 与全局 QPS） | ✅ 完成 | 令牌桶 + `ConcurrentHashMap`；先 IP 后全局，429 + `Retry-After` + `X-RateLimit-Scope` |
| 限流（L2：全局在途探测数） | ✅ 完成 | `Semaphore(64, fair)` + 有上界的排队（`max-wait-millis`），503 + `Retry-After` |
| 任务存储 / 异步查询 | ⬜ 未开始 | 计划：内存 + TTL |
| 指标 / 健康检查 | ⬜ 未开始 | 未引入 actuator |

代码量：主代码 1449 行（27 个文件），测试 1615 行（16 个文件）。

限流（L1）的完整设计、参数推导与验证方式见 [rate-limit.md](rate-limit.md)。

---

## 2. 技术栈与环境

| 项 | 版本 / 取值 | 备注 |
| --- | --- | --- |
| JDK | 21.0.12 LTS | 用到 `record`、`switch` 表达式、文本块 |
| Maven | 3.9.11 | `mvnw` 保留但未使用 |
| Spring Boot | 4.2.0（parent BOM） | 注意 Boot 4 用 **Jackson 3**（`tools.jackson.*`） |
| Web | spring-boot-starter-web | 内含 Spring MVC + 内嵌 Tomcat + `spring-boot-webmvc` |
| JSON | `tools.jackson.core:jackson-databind`（Jackson 3） | 由 starter 传递引入，不要手引 Jackson 2 |
| 测试 | spring-boot-starter-test + junit-platform-launcher | 后者仅供自定义测试报告器编译 |
| 接口文档 | springdoc-openapi-starter-webmvc-ui 3.2.1 | 生成 /v3/api-docs（Boot 4 需 springdoc 3.x） |
| 文档界面 | knife4j-openapi3-ui 4.5.0 | 只加静态页面 /doc.html，无传递依赖 |

依赖刻意保持精简：Guava、Netty、OkHttp、Resilience4j、任何 TCP/Ping 探测库、数据库驱动、Redis 客户端都没有。Lombok 只以 `provided` 引入，用于 `@Slf4j` 与 `@RequiredArgsConstructor`（值对象仍是 `record`，不用 Lombok 生成 getter/setter）；Knife4j 只引 `knife4j-openapi3-ui`（纯静态资源，零传递依赖），**没有**引它的 starter（会把 springdoc 2.x 拖进来，与 Boot 4 冲突）。

---

## 3. 代码结构

```
src/main/java/com/yueyou/probe
├── TcpProbeServiceApplication.java   启动类（@SpringBootApplication + @ConfigurationPropertiesScan）
├── config/
│   ├── ProbeProperties.java          probe.*（超时 + limits + engine 嵌套，含校验）
│   ├── RateLimitProperties.java      probe.ratelimit.*（含校验）
│   ├── ClockConfig.java              Clock bean（限流器注入，测试可换假时钟）
│   └── OpenApiConfig.java            OpenAPI 元信息（标题/版本/说明）
├── controller/
│   ├── ProbeController.java          HTTP 入口：POST /probe（单次）+ POST /probes（批量）
│   └── ApiExceptionHandler.java      统一 4xx / 503 错误响应
├── dto/
│   ├── ProbeRequest.java             单次请求模型（host/port/timeoutMs）
│   ├── ProbeResponse.java            单次结果载荷（6 字段）
│   ├── BatchProbeRequest.java        批量请求体
│   └── BatchProbeResponse.java       批量响应（保序 + 汇总）
├── domain/
│   ├── ProbeTarget.java              目标值对象（含校验与归一化）
│   ├── ProbeStatus.java              7 种结果状态
│   └── ProbeResult.java              一次探测的完整结果
├── service/                          接口 + 规则 + 异常
│   ├── ProbeService.java             单目标编排接口
│   ├── ProbeBatchService.java        批量编排接口
│   ├── TcpProbe.java                 单目标探测能力接口
│   ├── ProbeTimeouts.java            超时规则（缺省 / 截断 / 拒绝）
│   ├── ServerBusyException.java      闸门拒绝
│   └── impl/                         所有实现（@Service）
│       ├── ProbeServiceImpl.java     并发闸门（Semaphore）+ 有上界的排队 + 503
│       ├── ProbeBatchServiceImpl.java 批量调度：虚拟线程 + 批内并发 + 预算
│       └── TcpProbeImpl.java         JDK Socket 探测实现（内含 SocketFactory 接缝）
└── ratelimit/
    ├── RateLimitFilter.java          Filter 层：先 IP 后全局，429 + Retry-After
    ├── IpRateLimiter.java            每 IP 一个桶（ConcurrentHashMap）
    ├── GlobalRateLimiter.java        全局单桶（整机吞吐上限）
    ├── TokenBucket.java              令牌桶算法（单桶锁、惰性补充）
    └── Decision.java                 判定结果（allowed/remaining/retryAfter）
```

分层依赖方向：`controller → service（接口）→ service.impl（实现）→ domain`；`ratelimit` 是横切关注点（在 `controller` 之前的 Filter 层），只依赖 `config` 与 Spring Web；`config` 被各层读取、自身不依赖业务包；`dto` 只被 `controller` 使用，`domain` 不依赖任何上层、也不含 Spring 或 JSON 注解。

| 文件 | 行数 | 职责 |
| --- | --- | --- |
| `config/ProbeProperties.java` | 104 | `probe.*` 配置（超时 + limits + engine 嵌套），校验在紧凑构造器 |
| `config/RateLimitProperties.java` | 63 | `probe.ratelimit.*` 配置，校验在紧凑构造器 |
| `config/ClockConfig.java` | 17 | 提供 `Clock` bean（限流器注入，测试可换假时钟） |
| `config/OpenApiConfig.java` | 34 | OpenAPI 文档元信息（Knife4j 界面顶部展示） |
| `controller/ProbeController.java` | 87 | 两个 POST 入口：请求模型 → 领域对象 → 服务调用 → DTO |
| `controller/ApiExceptionHandler.java` | 55 | 参数/领域异常 → 400；排队超时 → 503 `ProblemDetail` |
| `dto/ProbeRequest.java` | 38 | 单次请求模型（host/port/timeoutMs），`toTarget()` 完成校验 |
| `dto/ProbeResponse.java` | 44 | 扁平化响应（6 字段，无冗余），`from(ProbeResult)` 映射 |
| `dto/BatchProbeRequest.java` | 39 | 批量请求体（targets / timeoutMs / concurrency） |
| `dto/BatchProbeResponse.java` | 40 | 批量响应（connected / skipped / durationMs / results） |
| `domain/ProbeTarget.java` | 48 | 归一化 + 校验（host/port 的**唯一**规则来源） |
| `domain/ProbeStatus.java` | 27 | 7 种结果状态（含批量专用的 `SKIPPED`） |
| `domain/ProbeResult.java` | 32 | 结果 + 工厂方法（防止语义误用） |
| `service/ProbeService.java` | 37 | 单目标编排**接口**（probe / availablePermits / maxInflight） |
| `service/ProbeBatchService.java` | 31 | 批量编排**接口**（probeAll） |
| `service/TcpProbe.java` | 24 | 探测能力**接口**（失败不抛异常） |
| service/ProbeTimeouts.java | 41 | 超时规则：缺省 2000、上限 10000、<=0 拒绝 |
| `service/ServerBusyException.java` | 37 | 排队超时/被中断的拒绝（→ 503，带 `waitedMillis`） |
| `service/impl/ProbeServiceImpl.java` | 97 | 全局在途闸门（`Semaphore`）+ 有上界的排队 + 503；排队时长只记日志 |
| `service/impl/ProbeBatchServiceImpl.java` | 122 | 批量调度：虚拟线程、批内并发、请求级预算 |
| `service/impl/TcpProbeImpl.java` | 133 | 探测引擎：DNS 分离、多 IP 回退、资源释放；内含 `SocketFactory` 接缝 |
| `ratelimit/*`（5 个文件，283 行） | 283 | IP + 全局令牌桶限流（见 [rate-limit.md](rate-limit.md)） |

---

## 4. 领域模型

### 4.1 `ProbeStatus`：7 种状态

把「不通」拆成 5 种可操作的原因，而不是笼统一个 `FAILED`：

| 状态 | 含义 | 典型场景 / 触发条件 |
| --- | --- | --- |
| `CONNECTED` | 三次握手成功 | 端口在监听 |
| `REFUSED` | 主机可达，对端拒绝 | 端口未监听、防火墙 REJECT（`ECONNREFUSED`） |
| `TIMEOUT` | 超时内未完成握手 | 防火墙 DROP、目标过载（`SocketTimeoutException`） |
| `UNREACHABLE` | 网络层不可达/被重置 | 无路由、`NoRouteToHostException`、其它 `IOException` |
| `DNS_FAILURE` | 域名解析失败 | `UnknownHostException` |
| `INVALID_TARGET` | 目标本身不可用 | 解析结果为空、解析被安全策略拒绝 |

为什么要拆：`REFUSED` 说明「网络通、服务没起」，该去查进程；`TIMEOUT` 说明「包被丢了」，该去查防火墙/安全组；`DNS_FAILURE` 说明「根本没连出去」。三者运维动作完全不同，合并成一个 `FAILED` 等于把信息丢掉。

### 4.2 `ProbeTarget`：校验放在哪里

构造即校验，非法输入在边界处快速失败（`IllegalArgumentException`）：

| 规则 | 处理 |
| --- | --- |
| `null` | 拒绝 |
| 首尾空白 | `trim()` 后为空则拒绝 |
| IPv6 方括号 | `[::1]` → 归一化为 `::1` |
| 长度上限 | 253 字符（DNS 域名上限） |
| 字符集 | 仅允许 `A-Z a-z 0-9 . _ : - [ ]`，拒绝空格、分号、斜杠等 |
| 端口范围 | 1–65535，越界拒绝 |

**为什么不在 Controller 里写校验**：规则只要写两遍就一定会分叉。Controller 只负责取参数，合法性由领域对象保证，将来批量接口复用同一个 `ProbeTarget` 即自动获得同一套规则。

字符集白名单还有一个副作用：`host=baidu.com; rm -rf /` 这种输入在构造期就被拒绝，不给任何拼接进命令行的机会（本服务本来也不执行 shell，这是纵深防御）。

### 4.3 `ProbeResult`：用工厂方法约束语义

```java
ProbeResult.connected(target, latencyMs, resolvedIp)   // 必然 connected=true, error=null
ProbeResult.failed(target, status, latencyMs, ip, error) // 传入 CONNECTED 会直接抛异常
```

`failed()` 显式拒绝 `CONNECTED`，避免「状态是通的但带了错误信息」这种自相矛盾的结果流到 API 层。`latencyMs` 为负也会被拒绝。

---

## 5. 探测引擎（核心）

### 5.1 探测语义

**能完成 TCP 三次握手就算连通**，不发送、不读取任何应用层数据，握手成功立即 `close()`。

这符合题目「TCP 连接探测」的字面含义：探测的是「端口是否可建立连接」，不是「服务是否健康」。发 HTTP 请求或读 banner 会引入协议依赖（目标可能不是 HTTP 服务）并拉长耗时。

### 5.2 执行流程

```
probe(target, timeout)
  │
  ├─ 1. 解析：InetAddress.getAllByName(host)
  │     ├─ UnknownHostException → DNS_FAILURE
  │     ├─ SecurityException    → INVALID_TARGET
  │     └─ 空数组               → INVALID_TARGET
  │
  ├─ 2. 逐个地址尝试（域名可能解析出多个 A/AAAA 记录）
  │     for address in addresses:
  │         socket = socketFactory.create()        ← 测试接缝
  │         socket.connect(new InetSocketAddress(address, port), timeoutMillis)
  │         ├─ 成功                → CONNECTED（返回该 IP 与本次耗时）
  │         ├─ SocketTimeout      → TIMEOUT
  │         ├─ ConnectException   → 消息含 "refused" ? REFUSED : UNREACHABLE
  │         ├─ NoRouteToHost      → UNREACHABLE
  │         └─ 其它 IOException    → UNREACHABLE
  │         finally: socket.close()
  │
  └─ 3. 全部失败 → 返回最后一次失败结果
```

四个刻意的设计点：

1. **DNS 与连接分离**：先解析、记录 `resolvedIp`，再连。这样「解析失败」和「连接失败」在结果里是两回事；也便于把实际尝试的 IP 回给调用方（排障时最想知道的就是「你连的是哪个 IP」）。
2. **多 IP 回退**：域名解析出多个地址时逐个尝试，任一成功即返回，不让一个坏 IP 拖死整个探测。代价是失败时最坏耗时 `地址数 × timeout`——这个代价在批量调度阶段必须用「请求级总预算」兜住（见第 10 节）。
3. **异常不穿透**：所有失败都转成 `ProbeResult`。调用方拿到的永远是「结果」，不是「异常」，API 层不必写 `try/catch` 猜语义。
4. **资源释放**：`try-with-resources` 保证成功/失败路径都 `close()`。socket 未连接时 `close()` 立即返回，不会阻塞。

### 5.3 超时的处理

```
Duration → millis
  <  probe.engine.min-timeout-ms（默认 1）     → 取下限   （避免 0/负数被 JDK 解释成"永不超时"）
  >  probe.engine.max-timeout-ms（默认 60000） → 截到上限 （避免调用方占住 socket）
```

两个边界都在 `probe.engine.*` 里，不写死在代码中：换机器、换网络环境时可以直接调 yaml，不用改代码重编译。

截断而不是报错：超时是「性能旋钮」不是「错误输入」，调用方传 10 秒而服务端只允许 2 秒，截断到 2 秒并正常返回结果，比抛 400 更有用。真正的非法值（`0`、负数）在 Controller 层就拒绝。

### 5.4 计时

用 `System.nanoTime()` 差值换算毫秒，不用 `currentTimeMillis()`：后者会被系统校时（NTP 回拨）影响，可能算出负数或异常大的耗时。对外的时间戳（如果需要）才用挂钟时间。

### 5.5 线程安全

`TcpProbeImpl` 无实例可变状态，唯一的字段是不可变的 `SocketFactory` 接缝，因此天然线程安全，可被 Spring 单例复用、被多个请求线程并发调用。每个请求各自持有自己的 socket，没有共享资源。

### 5.6 测试接缝 `SocketFactory`（嵌套在 `TcpProbeImpl` 内）

```java
public final class TcpProbeImpl implements TcpProbe {

    @FunctionalInterface
    interface SocketFactory { Socket create() throws IOException; }   // 包内可见

    public TcpProbeImpl() { this(Socket::new); }        // 生产路径，Spring 用这个
    TcpProbeImpl(SocketFactory factory) { ... }         // 测试注入假 socket
}
```

为什么做成**嵌套接口**而不是独立文件：它是这个实现自己的可测性细节，不属于 `service` 的接口契约；
放在类里还能让 `service/impl` 满足"只放 `*Impl` 类"的命名规则。

存在的唯一理由：`new Socket()` 写死在方法里时，「连接被拒绝」「DNS 无法路由」这些分支只能靠真实网络触发，既慢又不稳定。注入工厂后，测试可以塞一个 `connect()` 直接抛指定异常的假 socket，把 7 条映射分支全部覆盖（见 7.3）。

生产行为没有任何变化：默认工厂就是 `Socket::new`。

---

## 6. HTTP 层

> 字段级契约（请求/响应/错误/枚举取值/兼容性规则）集中维护在 [data-model.md](data-model.md)；目录与依赖结构见 [structure.md](structure.md)；本节只讲设计取舍。

### 6.1 接口

```
POST /api/v1/probe
Content-Type: application/json

{"host":"www.baidu.com","port":443,"timeoutMs":2000}
```

| 字段 | 必填 | 说明 |
| --- | --- | --- |
| `host` | 是 | 域名或字面 IP（IPv6 用 `[::1]` 或 `::1`） |
| `port` | 是 | 1–65535 |
| `timeoutMs` | 否 | 默认 2000，上限 10000，超出被截断 |

请求体绑定为 `dto/ProbeRequest`，再由它的 `toTarget()` 转成领域对象——参数不再散落在方法签名上。

响应 `200 OK`（6 个字段，无冗余）：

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

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `host` | string | 归一化后的目标主机（去空白、IPv6 去方括号） |
| `port` | int | 目标端口 |
| `status` | enum | 7 种状态之一（见 4.1），**判断是否连通只看它** |
| `latencyMs` | long | 本次探测耗时（含 DNS 解析与连接尝试）；`SKIPPED` 时为 0 |
| `resolvedIp` | string \| null | 实际尝试连接的 IP；DNS 失败或未执行时为 `null` |
| `error` | string \| null | 失败原因的可读描述；成功时为 `null` |

> 早先版本还有一个 `connected` 布尔字段，已删除：它与 `status == CONNECTED` 表达同一件事，
> 两个字段一旦不一致（例如以后新增状态），调用方无法判断该信哪个。

### 6.2 状态码约定（重要）

| 情况 | 状态码 | 理由 |
| --- | --- | --- |
| 探测成功 | `200` | — |
| 探测失败（超时/拒绝/DNS 失败/不可达） | **`200`** | 探测结果是**业务数据**，不是 HTTP 错误 |
| 请求参数非法（端口越界、host 非法字符、缺参数、类型不对） | `400` | 调用方写错了请求 |
| 服务端自身异常 | `500`（Spring 默认） | 不泄露堆栈 |

这条区分是刻意的：把「目标端口没开」包装成 `502/503` 会让调用方无法区分「我的请求错了」和「被探测的目标不通」——前者要改代码，后者是正常业务结论，可能需要重试或告警。

### 6.3 错误响应（RFC 9457）

```json
{
  "detail": "port must be in range 1..65535 but was 70000",
  "status": 400,
  "title": "Bad Request"
}
```

`ApiExceptionHandler` 统一处理三类输入错误：

| 异常 | 来源 |
| --- | --- |
| `IllegalArgumentException` | `ProbeTarget` 校验、`timeoutMs <= 0` |
| `MissingServletRequestParameterException` | 缺少 `host` / `port` |
| `MethodArgumentTypeMismatchException` | `port=abc` 这类类型错误 |

### 6.4 为什么两个接口都用 POST

单次探测原本是 `GET /api/v1/probe`（只读、幂等，用 GET 也说得通），现已统一为 `POST`。取舍如下：

| 维度 | GET + query | **POST + JSON（当前）** |
| --- | --- | --- |
| 与批量接口一致性 | 调用方要维护两套拼参逻辑 | 一套：都是 `{"host","port","timeoutMs"}` |
| 参数扩展 | 加字段就要动 URL、改文档 | 加字段只加 JSON key，向后兼容 |
| 敏感内容 | 落在 URL 里，会被日志/代理记录 | 在 body 里，不进访问日志 |
| 浏览器直开 | 可以 | 不行（需要 `curl` 或前端） |
| 缓存语义 | 天然可缓存 | 不缓存（探测结果本来就有时效性） |

最终选择统一 POST，理由是**一致性与可演进性优先于“浏览器能直接打开”这点便利**：
两个接口的参数结构本来就一样（目标 + 超时），统一后调用方只需一套客户端封装；
而且探测接口未来要加字段（比如 `retries`、`sourceInterface`），body 扩展比 query 扩展干净得多。

代价也明确：不能用浏览器地址栏直接验证，且 `GET /api/v1/probe` 现在返回 `405`（有 e2e 用例守着）。
这属于有意的破坏性变更，已在 [data-model.md](data-model.md) 的兼容性表里标注。

### 6.5 批量接口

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

同一份例子也能直接在 Knife4j 的 `/doc.html` 里点"调试"发出去——DTO 上带了这个多目标 `example`，
界面默认填好的就是这 4 个目标（`BatchProbeRequest` 的 `@Schema(example = ...)`）。

| 字段 | 必填 | 说明 |
| --- | --- | --- |
| `targets` | 是 | 1–20 个目标（上限可配 `probe.limits.max-targets-per-request`） |
| `timeoutMs` | 否 | 单目标连接超时，默认 2000、上限 10000 |
| `concurrency` | 否 | 批内并发度，默认 8；超过目标数时自动收敛 |

响应 `200 OK`（实测，4 个顶层字段）：

```json
{
  "connected": 1,
  "skipped": 0,
  "durationMs": 23,
  "results": [
    {"host":"www.baidu.com","port":443,"status":"CONNECTED","latencyMs":14,
     "resolvedIp":"36.152.44.93","error":null},
    {"host":"127.0.0.1","port":1,"status":"REFUSED","latencyMs":0,
     "resolvedIp":"127.0.0.1","error":"Connection refused: getsockopt"},
    {"host":"no-such-host.invalid","port":80,"status":"DNS_FAILURE","latencyMs":8,
     "resolvedIp":null,"error":"cannot resolve host: no-such-host.invalid"}
  ]
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `connected` | int | 状态为 `CONNECTED` 的目标数，用于判断"是否全部可达" |
| `skipped` | int | 状态为 `SKIPPED` 的目标数（预算耗尽 / 服务繁忙 / 中断），用于判断"有没有漏测" |
| `durationMs` | long | 整批耗时 |
| `results` | array | 每目标一个 `ProbeResponse` 结构相同的对象，**顺序与请求一致**；总数即 `results.size()` |

> 早先版本有 `requested` 字段，已删除：它就是 `results.size()`，属于重复计数。

三条关键约定：

1. **结果保序**：`results[i]` 严格对应 `targets[i]`，调用方不需要比对 IP/端口；
2. **部分失败不影响整体**：某个目标没执行（预算耗尽 / 服务繁忙 / 处于冷却）时标 `SKIPPED` 并给出原因，其余照常返回；
3. **整批有总预算**：默认 10 秒（`probe.limits.request-deadline`），超出的目标标 `SKIPPED`，接口不会被 20 个不可达目标拖到几十秒。

超过上限时返回 `400`，与单接口风格一致：

```json
{"detail":"too many targets: 21, at most 20","status":400,"title":"Bad Request"}
```

**为什么是同步而不是"提交任务 + 轮询"**：当前上限 20 个目标、总预算 10 秒，同步返回对调用方最简单，也省掉一套任务存储与 TTL 清理；如果将来出现"上千目标、分钟级"的需求，再演进成异步任务模型（`202` + `probeId` + 轮询），接口形态可以共存。

---

### 6.6 接口文档（springdoc + Knife4j）

| 地址 | 内容 |
| --- | --- |
| `/doc.html` | **Knife4j 接口界面**（中文、可调试、支持离线导出） |
| `/v3/api-docs` | OpenAPI 3.1 JSON（可被 Postman / Apifox 直接导入） |
| `/v3/api-docs/swagger-config` | 文档分组配置；Knife4j 启动时先拉它，拿不到就显示空列表 |

依赖：

- `org.springdoc:springdoc-openapi-starter-webmvc-ui:3.2.1` —— 生成 OpenAPI 文档（Boot 4 必须 springdoc 3.x，2.x 只支持 Boot 3）；
- `com.github.xiaoymin:knife4j-openapi3-ui:4.5.0` —— 只含一个静态页面（`META-INF/resources/doc.html` + `webjars/`），**无任何传递依赖**。

为什么不是 `knife4j-openapi3-jakarta-spring-boot-starter`：那个 starter 会把 springdoc 2.x 一起拉进来，
与 Boot 4 的 Spring Framework 7 不兼容。Knife4j 的界面本质是一个 Vue 单页应用，
数据全从 springdoc 的 JSON 端点取，所以「只加 UI、不动文档引擎」是既能用又不炸依赖的做法。

文档内容来源分两处：

- **结构**由代码自动推导：record 字段 → `components.schemas`，`@PostMapping` → `paths`，枚举 → `allowableValues`；
- **语义**由注解补充：`@Tag`（分组）、`@Operation`（摘要/说明）、`@Schema(description/example)`（字段含义与示例）。每个字段都带 `example`；
  数组字段（`targets`、`results`）用「`@ArraySchema` 写约束 + `@Schema(example = """[...]""")` 写示例」的组合，
  springdoc 会把示例解析成真正的 JSON 数组，Knife4j/Postman 能直接拿来调试。

刻意没做的事：

1. **不加 `springdoc-openapi-maven-plugin`** —— 文档是运行期产物，构建期生成会与代码不同步；
2. **不把文档路径计入限流** —— `RateLimitFilter` 排除 `/doc.html`、`/webjars`、`/v3/api-docs`、`/swagger-ui`、`/actuator`。
   Knife4j 一个页面要并发拉十几个静态资源，算进配额的话打开一次文档就把自己的额度打光了
   （有 `RateLimitFilterTest.doesNotLimitDocumentationPaths` 守着这个行为）。

---


## 7. 测试

### 7.1 三条线

| 分类 | 标记 | 数量 | 证明什么 |
| --- | --- | --- | --- |
| 真实连接 | `@Tag("real")` | 8 | 确实连得上、确实被拒绝、域名确实解析 |
| Stub 虚拟 | `@Tag("stub")` | 50 | 每种失败都被归到正确状态、资源不泄漏、限流/闸门/批量调度行为 |
| 真实 HTTP 端到端 | `@Tag("e2e")` | 11 | 起真 Tomcat + 真 `HttpClient`，报文/状态码与线上一致（含 Knife4j 界面） |

三类用例不互相替代：

- 真实用例证明「引擎在真网络上行为正确」；
- 虚拟用例证明「引擎在每一种异常下行为正确」——无路由、socket 创建失败、连接失败后是否 close 这类分支在真实环境无法稳定构造；
- 端到端用例证明「经过 Tomcat 与序列化之后，调用方实际收到的报文正确」——MockMvc 绕过了容器与真实 HTTP 编解码，抓不到这类问题。

**每个行为只在一层测一次**，对应的分工表：

| 行为 | 归属层 | 理由 |
| --- | --- | --- |
| 目标归一化与拒绝（host/端口） | 引擎测试（构造期） | 纯对象逻辑，最便宜的失败点 |
| 真实连通 / 拒绝 / DNS 失败 | 引擎真实测试 | 依赖操作系统真实行为 |
| 异常 → 状态映射（7 条分支） | 引擎 Stub 测试 | 真实环境造不出「无路由」「创建 socket 失败」 |
| 资源释放（close） | 引擎 Stub 测试 | 只有假 socket 能观测 |
| HTTP 状态码 / 报文 / Content-Type | 端到端测试 | 必须经过 Tomcat 与序列化 |
| 超时默认值与上限截断 | Controller 虚拟测试 | 需要捕获真实传入的 `Duration`，HTTP 层观测不到 |

### 7.2 用例清单

**真实连接（8）** —— `TcpProbeImplRealTest` + `TcpProbeImplOnlineTest`

| 用例 | 场景 | 断言 |
| --- | --- | --- |
| `connectsToRealListener`（参数化：`127.0.0.1` / `localhost`） | 本地 `ServerSocket` 监听随机端口 | `CONNECTED`、`resolvedIp` 是 IP 字面量 |
| `reportsRefusedForClosedPort` | 拿一个空闲端口后关闭 | `REFUSED` |
| `reportsDnsFailureForUnresolvableHost` | `no-such-host.invalid`（RFC 6761 保留域） | `DNS_FAILURE`、`resolvedIp=null` |
| `doesNotBlockLongerThanTimeoutForSilentlyDroppedAddress` | `192.0.2.1`（RFC 5737 TEST-NET-1） | 不会 `CONNECTED`，耗时 ≤ 预算 ×3 |
| `treatsNonPositiveTimeoutAsMinimalInsteadOfHanging` | `Duration.ZERO` | 不挂死，正常返回 |
| `normalizesAndValidatesTargetsBeforeProbing` | `[::1]`、空 host、空格、`; rm -rf /`、端口 0/65536 | 归一化为 `::1`；非法输入构造期抛异常 |
| `resolvesRealDomainAndConnects` | `www.baidu.com:443`（公网） | `CONNECTED`、记录 IP、秒级返回 |

**Stub 虚拟（48）**

| 测试类 | 数量 | 覆盖 |
| --- | --- | --- |
| `TcpProbeImplStubTest` | 7 | 异常 → 状态映射：`refused`/`timed out`/`SocketTimeout`/`NoRouteToHost`/其它 `IOException`/socket 创建失败/失败路径也 `close()` |
| `ProbeControllerContractTest` | 5 | 7 字段 JSON 契约、默认超时、上限截断、`timeoutMs=0` → 400、排队超时 → 503 + `Retry-After` |
| `ProbeControllerBatchContractTest` | 7 | 批量保序与汇总、空 targets、端口越界、非法 host 字符、`timeoutMs=0`、默认超时生效、JSON 语法错误 → 400 problem+json |
| `ProbeServiceTest` | 9 | 排队等满再拒、许可在预算内释放则成功、`max-wait=0` 立即拒、中断还原标志、异常/成功均归还许可、非法配置 |
| `ProbeBatchServiceTest` | 5 | 结果保序（慢目标在前也不乱序）、批内并发 ≤ concurrency、预算耗尽 → `SKIPPED`、服务繁忙 → `SKIPPED`、空/超量批量 → 400 |
| `IpRateLimiterTest` | 8 | 突发耗尽、时间恢复、`Retry-After` 取整、IP 隔离、空闲回收、容量上限、10 线程并发不超发、配置校验 |
| `GlobalRateLimiterTest` | 4 | 全局桶突发耗尽、时间恢复、`Retry-After` 取整、配置校验 |
| `RateLimitFilterTest` | 5 | 放行 + 头、`scope=ip`、`scope=global`（跨 IP 生效）、IP 隔离、`enabled=false` |
| `RateLimitPropertiesTest` | 2 | `@DefaultValue` 生效、8 项属性可覆盖 |
| `ProbePropertiesTest` | 3 | `probe.*` 默认值被钉死（与 docs/timeout.md 对齐）、可覆盖、非法超时启动即失败 |

**真实 HTTP 端到端（6）** —— `ProbeHttpEndToEndTest`，`@SpringBootTest(RANDOM_PORT)` + JDK `HttpClient`

| 用例 | 请求 | 断言 |
| --- | --- | --- |
| `probesRealListeningPortOverHttp` | 本机 `ServerSocket` 监听端口 | `200`、`Content-Type: application/json`、`CONNECTED`、`resolvedIp=127.0.0.1` |
| `reportsRefusedForClosedPortOverHttp` | 已关闭的端口 | `200` + `REFUSED`（探测失败不是 HTTP 错误） |
| `rejectsIllegalPortOverHttp` | `port=70000` | `400`，`detail` 含 `port must be in range 1..65535` |
| `rejectsNonNumericPortOverHttp` | `port=abc` | `400`（类型不匹配） |
| `rejectsMissingHostOverHttp` | 只传 `port` | `400`，`detail` 提到 `host` |
| `rejectsIllegalHostCharactersOverHttp` | URL 编码的 `; rm -rf /` | `400`，`detail` 含 `unsupported characters` |

### 7.3 测试报告器

`support/ConsoleTestReporter` 实现 JUnit Platform 的 `TestExecutionListener`，通过 `src/test/resources/META-INF/services/org.junit.platform.launcher.TestExecutionListener` 用 ServiceLoader 自动注册（test 作用域，不进 jar）。

每次 `mvn test` 输出：

```
[TEST] PASS stub              37ms  ProbeControllerContractTest.returnsCompleteJsonContract
[TEST] PASS e2e              465ms  ProbeHttpEndToEndTest.probesRealListeningPortOverHttp
[TEST] PASS online+real       32ms  TcpProbeImplOnlineTest.resolvesRealDomainAndConnects
[TEST] PASS real               8ms  TcpProbeImplRealTest.connectsToRealListener
[TEST] 汇总：通过 25 / 跳过 0 / 失败 0，耗时 4.25s
[TEST] 分类：e2e 6，online+real 1，real 7，stub 11
```

失败时额外打印原因行；被 `assumeTrue` 跳过的用例显示为 `SKIP` 并给出跳过原因。

### 7.4 运行方式

```powershell
mvn test                             # 全量 25
mvn test -Dgroups=real               # 只跑真实连接（8，约 0.5s）
mvn test -Dgroups=stub               # 只跑虚拟测试（11，约 0.2s）
mvn test -Dgroups=e2e                # 只跑真实 HTTP 端到端（6，约 2.5s）
mvn test -DexcludedGroups=online     # 排除依赖公网的用例
mvn test -Dtest=TcpProbeImplStubTest              # 单个类
mvn test -Dtest=TcpProbeImplRealTest#connectsToRealListener   # 单个方法（参数化会跑两个输入）
```

公网用例在 DNS 不可用时通过 `assumeTrue` 跳过（而不是失败），所以离线/内网环境下整套测试仍然绿。

---

## 8. 手工验证

```powershell
mvn spring-boot:run          # 默认 8080
```

另开窗口：

```powershell
curl.exe "http://localhost:8080/api/v1/probe?host=www.baidu.com&port=443"
curl.exe "http://localhost:8080/api/v1/probe?host=127.0.0.1&port=1"
curl.exe "http://localhost:8080/api/v1/probe?host=no-such-host.invalid&port=80"
curl.exe "http://localhost:8080/api/v1/probe?host=www.baidu.com&port=70000"
```

实测结果（2026-11-27，本机）：

| 请求 | 结果 |
| --- | --- |
| `www.baidu.com:443` | `200` `CONNECTED`，13ms，`resolvedIp=36.152.44.93` |
| `127.0.0.1:1` | `200` `REFUSED`，10ms，`error=Connection refused: getsockopt` |
| `no-such-host.invalid:80` | `200` `DNS_FAILURE`，`resolvedIp=null` |
| `www.baidu.com:70000` | `400` `port must be in range 1..65535 but was 70000` |
| 缺少 `host` | `400` 缺少必填参数 |

---

## 9. 关键设计取舍

| 决策 | 备选 | 为什么这么选 |
| --- | --- | --- |
| 自研 `Socket` 探测 | Netty / OkHttp / commons-net | 题目明令禁止第三方探测组件；`Socket.connect(addr, timeout)` 本身已足够表达「TCP 连通性」 |
| 失败返回 `200` + `status` | 4xx/5xx 区分失败原因 | 探测结果属于业务数据；用 HTTP 错误码表达会与「请求写错了」混淆 |
| 校验放在 `ProbeTarget` | Controller 里逐个 `if` | 单一事实来源，批量接口复用同一规则；避免两处规则分叉 |
| DTO 与 domain 分离 | 直接序列化 `ProbeResult` | 领域对象一旦加内部字段就会泄漏到 API；当前扁平结构也比嵌套 `target.host` 好用 |
| 超时上限「截断」 | 超限返回 400 | 超时是性能参数，调用方传大值属正常诉求，截断比报错友好 |
| 包内构造器注入 `TcpProbeImpl.SocketFactory` | 反射 mock / 静态工厂 | 不引入 mock 框架到生产代码；接缝最小（一个嵌套接口），生产路径完全不变 |
| 单构造器不标 `@Autowired` | 每个构造器都标 | Spring 4.3 起"唯一构造器"自动注入；只有 `TcpProbeImpl` 因有测试构造器才显式标 `@Autowired` |
| 并发满时先排队 200ms 再 503 | 立刻 503 | 瞬时抖动不该浪费可用容量；上界可配（`0` 回到立即失败），且排队与连接超时解耦 |
| `nanoTime` 计时 | `currentTimeMillis` | 避免系统校时导致耗时异常 |
| Lombok 只用于构造器与日志 | 手写构造器 + `LoggerFactory` | 项目里值对象都是 `record`，Lombok 能省的样板本来就少；只在"纯赋值构造器"和 logger 声明上用它，避免 `@Data` 把不可变对象变回可变 |

---

## 10. 已知限制（诚实清单）

1. **只有单次探测**：没有批量接口；调用方要探 20 个目标就得发 20 次请求。
2. **没有限流**：任何人可以无限打这个接口，也没有并发闸门保护被探测目标。
3. **无任务存储**：结果即取即走，没有历史、没有异步任务、无法回查。
4. **DNS 解析无法限时**：`InetAddress.getAllByName` 的超时由系统 resolver 决定，极端情况下可能拖长（连接超时只覆盖 `connect` 阶段）。
5. **多 IP 串行回退**：域名解析出 N 个地址时最坏耗时 `N × timeout`；批量接口必须加「请求级总预算」，否则单请求可能几十秒。
6. **GET 语义的边界**：长超时请求会占用一个 Tomcat 请求线程（默认 200），并发高时应在接入层限流或改异步。
7. **无鉴权、无 SSRF 防护**：定位是内网运维工具，默认可探测任意地址；若对外暴露需要加认证和私网地址黑名单。
8. **无可观测性**：没有 actuator、没有 Micrometer 指标、没有请求日志规范（只有 Spring 默认日志）。
9. **未配置优雅停机**：`server.shutdown` 未设置，进程被 kill 时在途探测会被中断。

---

## 11. 下一步（按优先级）

| 优先级 | 任务 | 涉及 | 对应 plan |
| --- | --- | --- | --- |
| P1 | 目标级冷却（同一 `host:port` 5 秒内不重复探测） | `service/ProbeBatchService` | 5.4 |
| P0 | 请求级总预算：`targets × timeout` 超限时剩余目标标 `SKIPPED` | 同上 | 5.1 |
| P1 | 令牌桶限流（按 IP 的 QPS + burst）+ 429 + `Retry-After` | `ratelimit/` | 5.3 |
| P1 | 异步任务模型（提交返回 ID、轮询结果、内存 TTL 存储） | `task/` | 4.1、4.2 |
| P2 | 指标与健康检查（actuator + Micrometer） | `pom.xml`、`config/` | 5.5 |
| P2 | 统一异常处理扩展到 405/415/429 | `ApiExceptionHandler` | 4.4 |
| P3 | `verify.ps1` / `verify.sh` 一键端到端验证 + README | `scripts/`、`README.md` | 6、8 |

---

## 12. 命令速查

```powershell
# 构建与测试
mvn clean test
mvn test -Dgroups=real
mvn test -Dgroups=stub
mvn clean package -DskipTests

# 本机 Maven 仓库不可写时的替换（当前工作区环境）
mvn test "-Dmaven.repo.local=C:\Users\chenliyuan\Desktop\xiqiaoyun\.m2repo"

# 启动与手工验证
mvn spring-boot:run
curl.exe "http://localhost:8080/api/v1/probe?host=www.baidu.com&port=443"
```
