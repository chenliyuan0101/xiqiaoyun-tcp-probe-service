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
| 结果语义化（6 种状态） | ✅ 完成 | 区分「端口没开」和「网络不通」 |
| HTTP 接口 | ✅ 完成 | `GET /api/v1/probe`，单目标 |
| 参数校验与错误响应 | ✅ 完成 | RFC 9457 `ProblemDetail` |
| 测试（真实 + 虚拟 + 端到端） | ✅ 50 个用例 | 见第 7 节 |
| 批量探测 | ⬜ 未开始 | 计划中的 `POST /api/v1/probes` |
| 限流（L1：IP 与全局 QPS） | ✅ 完成 | 令牌桶 + `ConcurrentHashMap`；先 IP 后全局，429 + `Retry-After` + `X-RateLimit-Scope` |
| 限流（L2：全局在途探测数） | ✅ 完成 | `Semaphore(64, fair)` + `ProbeService`，503 + `Retry-After` |
| 任务存储 / 异步查询 | ⬜ 未开始 | 计划：内存 + TTL |
| 指标 / 健康检查 | ⬜ 未开始 | 未引入 actuator |

代码量：主代码 847 行（21 个文件），测试 1045 行（12 个文件）。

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
| 测试 | spring-boot-starter-test + `junit-platform-launcher` | 后者仅供自定义测试报告器编译 |

依赖刻意保持精简：**没有** Lombok、Guava、Netty、OkHttp、Resilience4j、任何 TCP/Ping 探测库、数据库驱动、Redis 客户端。

---

## 3. 代码结构

```
src/main/java/com/yueyou/probe
├── TcpProbeServiceApplication.java   启动类
├── controller/
│   ├── ProbeController.java          HTTP 入口，单次探测
│   └── ApiExceptionHandler.java      统一 4xx 错误响应
├── dto/
│   └── ProbeResponse.java            对外响应载荷（扁平 JSON）
├── domain/
│   ├── ProbeTarget.java              目标值对象（含校验与归一化）
│   ├── ProbeStatus.java              结果状态枚举
│   └── ProbeResult.java              一次探测的完整结果
├── service/
│   ├── TcpProbe.java                 探测能力接口
│   ├── ProbeService.java             并发闸门（Semaphore）+ 503
│   ├── ServerBusyException.java      闸门拒绝
│   ├── ProbeLimitsProperties.java    probe.limits.* 配置
│   ├── ProbeServiceConfig.java       装配
│   └── impl/
│       ├── SocketTcpProbe.java       自研实现（@Service）
│       └── SocketFactory.java        包内可见的 socket 创建接缝（可测性）
└── ratelimit/
    ├── TokenBucket.java              令牌桶算法（单桶锁、惰性补充）
    ├── IpRateLimiter.java            ConcurrentHashMap<IP, 桶> + 容量 + 回收
    ├── GlobalRateLimiter.java        全局单桶（整机吞吐上限）
    ├── Decision.java                 判定结果（allowed/remaining/retryAfter）
    ├── RateLimitProperties.java      probe.ratelimit.* 配置（record + @DefaultValue）
    ├── RateLimitConfig.java          装配（注入 Clock）
    └── RateLimitFilter.java          Filter 层：先 IP 后全局，429 + Retry-After
```

分层依赖方向：`controller → service → domain`，`ratelimit` 是横切关注点（被 `controller` 之前的过滤器使用），只依赖 `domain` 之外的 JDK 与 Spring Web；`dto` 只被 `controller` 使用，`domain` 不依赖任何上层、也不含 Spring 或 JSON 注解。

| 文件 | 行数 | 职责 |
| --- | --- | --- |
| `controller/ProbeController.java` | 57 | 解析参数 → 构造目标 → 调引擎 → 转 DTO |
| `controller/ApiExceptionHandler.java` | 32 | 参数/领域异常 → 400 `ProblemDetail` |
| `dto/ProbeResponse.java` | 28 | 扁平化响应，`from(ProbeResult)` 映射 |
| `domain/ProbeTarget.java` | 44 | 归一化 + 校验（host/port 的**唯一**规则来源） |
| `domain/ProbeStatus.java` | 21 | 6 种结果状态 |
| `domain/ProbeResult.java` | 32 | 结果 + 工厂方法（防止语义误用） |
| `service/TcpProbe.java` | 24 | 接口约定（失败不抛异常） |
| `service/impl/SocketTcpProbe.java` | 115 | 探测引擎 |
| `service/impl/SocketFactory.java` | 16 | 测试接缝 |
| `ratelimit/*`（7 个文件，351 行） | 351 | IP + 全局令牌桶限流（见 [rate-limit.md](rate-limit.md)） |

---

## 4. 领域模型

### 4.1 `ProbeStatus`：6 种状态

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
  < 1ms     → 1ms      （避免 0/负数被 JDK 解释成"永不超时"）
  > 60000ms → 60000ms  （避免调用方占住线程 indefinitely）
```

截断而不是报错：超时是「性能旋钮」不是「错误输入」，调用方传 10 秒而服务端只允许 2 秒，截断到 2 秒并正常返回结果，比抛 400 更有用。真正的非法值（`0`、负数）在 Controller 层就拒绝。

### 5.4 计时

用 `System.nanoTime()` 差值换算毫秒，不用 `currentTimeMillis()`：后者会被系统校时（NTP 回拨）影响，可能算出负数或异常大的耗时。对外的时间戳（如果需要）才用挂钟时间。

### 5.5 线程安全

`SocketTcpProbe` 无实例可变状态，唯一的字段是不可变的 `SocketFactory`，因此天然线程安全，可被 Spring 单例复用、被多个请求线程并发调用。每个请求各自持有自己的 socket，没有共享资源。

### 5.6 测试接缝 `SocketFactory`

```java
@FunctionalInterface
interface SocketFactory { Socket create() throws IOException; }

public SocketTcpProbe() { this(Socket::new); }   // 生产路径，Spring 用这个
SocketTcpProbe(SocketFactory factory) { ... }    // 包内可见，测试用
```

存在的唯一理由：`new Socket()` 写死在方法里时，「连接被拒绝」「DNS 无法路由」这些分支只能靠真实网络触发，既慢又不稳定。注入工厂后，测试可以塞一个 `connect()` 直接抛指定异常的假 socket，把 7 条映射分支全部覆盖（见 7.3）。

生产行为没有任何变化：默认工厂就是 `Socket::new`。

---

## 6. HTTP 层

### 6.1 接口

```
GET /api/v1/probe?host={host}&port={port}[&timeoutMs={ms}]
```

| 参数 | 必填 | 说明 |
| --- | --- | --- |
| `host` | 是 | 域名或字面 IP（IPv6 用 `[::1]` 或 `::1`） |
| `port` | 是 | 1–65535 |
| `timeoutMs` | 否 | 默认 2000，上限 10000，超出被截断 |

响应 `200 OK`：

```json
{
  "host": "www.baidu.com",
  "port": 443,
  "status": "CONNECTED",
  "connected": true,
  "latencyMs": 13,
  "resolvedIp": "36.152.44.93",
  "error": null
}
```

| 字段 | 说明 |
| --- | --- |
| `status` | 6 种状态之一，机器判断用 |
| `connected` | 布尔便捷字段，等价于 `status == CONNECTED` |
| `latencyMs` | 本次探测耗时（含 DNS 解析与连接尝试） |
| `resolvedIp` | 实际尝试连接的 IP；DNS 失败时为 `null` |
| `error` | 失败原因的人类可读描述；成功时为 `null` |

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

### 6.4 为什么用 GET

探测是**只读**操作：不改服务端状态、可重复、幂等，因此用 `GET` + query 参数最自然——浏览器能直接打开，`curl` 一条命令就能验证，也不需要 Content-Type。等做批量探测时，目标数量上去了、URL 装不下，才换成 `POST /api/v1/probes` + JSON body。

---

## 7. 测试

### 7.1 三条线

| 分类 | 标记 | 数量 | 证明什么 |
| --- | --- | --- | --- |
| 真实连接 | `@Tag("real")` | 8 | 确实连得上、确实被拒绝、域名确实解析 |
| Stub 虚拟 | `@Tag("stub")` | 11 | 每种失败都被归到正确状态、资源不泄漏、超时参数行为 |
| 真实 HTTP 端到端 | `@Tag("e2e")` | 6 | 起真 Tomcat + 真 `HttpClient`，报文/状态码与线上一致 |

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

**真实连接（8）** —— `SocketTcpProbeRealTest` + `SocketTcpProbeOnlineTest`

| 用例 | 场景 | 断言 |
| --- | --- | --- |
| `connectsToRealListener`（参数化：`127.0.0.1` / `localhost`） | 本地 `ServerSocket` 监听随机端口 | `CONNECTED`、`resolvedIp` 是 IP 字面量 |
| `reportsRefusedForClosedPort` | 拿一个空闲端口后关闭 | `REFUSED` |
| `reportsDnsFailureForUnresolvableHost` | `no-such-host.invalid`（RFC 6761 保留域） | `DNS_FAILURE`、`resolvedIp=null` |
| `doesNotBlockLongerThanTimeoutForSilentlyDroppedAddress` | `192.0.2.1`（RFC 5737 TEST-NET-1） | 不会 `CONNECTED`，耗时 ≤ 预算 ×3 |
| `treatsNonPositiveTimeoutAsMinimalInsteadOfHanging` | `Duration.ZERO` | 不挂死，正常返回 |
| `normalizesAndValidatesTargetsBeforeProbing` | `[::1]`、空 host、空格、`; rm -rf /`、端口 0/65536 | 归一化为 `::1`；非法输入构造期抛异常 |
| `resolvesRealDomainAndConnects` | `www.baidu.com:443`（公网） | `CONNECTED`、记录 IP、秒级返回 |

**Stub 虚拟（11）**

| 用例 | 桩行为 | 断言 |
| --- | --- | --- |
| `reportsRefusedForConnectionRefusedMessage` | `ConnectException("Connection refused: connect")` | `REFUSED` |
| `treatsNonRefusedConnectExceptionAsUnreachable` | `ConnectException("Connection timed out…")` | `UNREACHABLE` |
| `reportsTimeoutForSocketTimeoutException` | `SocketTimeoutException` | `TIMEOUT`，错误含超时毫秒 |
| `reportsUnreachableForNoRouteToHost` | `NoRouteToHostException` | `UNREACHABLE` |
| `reportsUnreachableForOtherIoFailure` | `IOException("connection reset by peer")` | `UNREACHABLE` |
| `reportsUnreachableWhenSocketCannotBeCreated` | 工厂直接抛 `IOException` | `UNREACHABLE` |
| `closesSocketEvenWhenConnectFails` | 记录 `close()` 的假 socket | 失败路径也 `close()` |
| `returnsCompleteJsonContract` | 可编程桩探针 | 7 个 JSON 字段逐一核对 |
| `usesDefaultTimeoutWhenOmitted` | 同上 | 实际传入 2000ms |
| `clampsTimeoutToConfiguredMaximum` | 同上 | `timeoutMs=60000` 被截断为 10000ms |
| `rejectsNonPositiveTimeout` | 同上 | `timeoutMs=0` → 400 |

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
[TEST] PASS online+real       32ms  SocketTcpProbeOnlineTest.resolvesRealDomainAndConnects
[TEST] PASS real               8ms  SocketTcpProbeRealTest.connectsToRealListener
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
mvn test -Dtest=SocketTcpProbeStubTest              # 单个类
mvn test -Dtest=SocketTcpProbeRealTest#connectsToRealListener   # 单个方法（参数化会跑两个输入）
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
| 包内构造器注入 `SocketFactory` | 反射 mock / 静态工厂 | 不引入 mock 框架到生产代码；接缝最小（16 行），生产路径完全不变 |
| `nanoTime` 计时 | `currentTimeMillis` | 避免系统校时导致耗时异常 |
| 不用 Lombok | 手写 `record` | 少一层注解处理器，编译期行为透明，面试可解释清楚 |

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
| P0 | 批量探测 `POST /api/v1/probes` + 虚拟线程 + 并发闸门 + 结果保序 | `ProbeBatchService`、`dto/`、`controller/` | 4.1、5.2 |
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
