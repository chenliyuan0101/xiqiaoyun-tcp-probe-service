# TCP 连接探测服务（tcp-probe-service）

一个用于**探测目标 `host:port` 的 TCP 端口是否可连通**的 HTTP 服务：单次探测 + 批量探测，
探测结果语义化（不是笼统的 failed），并带两层限流（按 IP / 全局 QPS）与全局并发闸门。

- 只用 JDK 的 `Socket` 完成探测（**没有**任何第三方探测/网络库）
- 探测不通是**正常业务结果**（`200` + `status`），不是 HTTP 错误
- 批量请求有总预算，超时目标标 `SKIPPED`，接口不会被拖到分钟级
- 自带接口文档界面：Knife4j `/doc.html`
- 题目来源：`docs/犀思云-试题.pdf`（北京悦游信息技术有限公司 笔试题）

---

## 1. 功能一览

| 能力 | 说明 |
| --- | --- |
| 单次探测 `POST /api/v1/probe` | 一个 `host:port`，返回状态、耗时、解析到的 IP、失败原因 |
| 批量探测 `POST /api/v1/probes` | 一次最多 20 个目标，批内并发、结果保序、整批限时 |
| 结果语义化 | `CONNECTED` / `REFUSED` / `TIMEOUT` / `UNREACHABLE` / `DNS_FAILURE` / `INVALID_TARGET` / `SKIPPED` |
| 限流（L1） | 每 IP 令牌桶 + 全局令牌桶，超限 `429` + `Retry-After` |
| 并发闸门（L2） | 全局在途数 `Semaphore`，满了先短暂排队（默认 200ms），仍满则 `503` |
| 接口文档 | Knife4j `/doc.html`，OpenAPI JSON `/v3/api-docs` |
| 可测性 | 探测引擎有 socket 注入接缝；测试分 `stub` / `real` / `online` / `e2e` 四档 |

---

## 2. 环境要求

| 项 | 版本 |
| --- | --- |
| JDK | **21**（用到 `record`、虚拟线程、`Duration`） |
| Maven | 3.9+（也可以用项目自带的 `mvnw`） |
| 端口 | 默认 `8080`，可用 `--server.port=` 覆盖 |

已用 `Spring Boot 4.2.0` / `Java 21.0.12` / `Maven 3.9.11` 验证。

---

## 3. 快速开始

### 3.1 构建

```bash
mvn clean package
```

产物：`target/tcp-probe-service-0.0.1-SNAPSHOT.jar`

> 如果本机 `~/.m2` 无写权限（企业环境常见），加一个可写目录：
> `mvn -Dmaven.repo.local=/path/to/repo clean package`

### 3.2 启动

```bash
java -jar target/tcp-probe-service-0.0.1-SNAPSHOT.jar
```

看到 `Tomcat started on port 8080` 即成功。

### 3.3 打开接口文档

浏览器访问 **<http://localhost:8080/doc.html>**

- 左侧是 `探测` 分组，两个接口都在里面
- 点「调试」→「发送」，请求体已经预填了示例（4 个目标的批量例子）

### 3.4 发第一个请求

Windows PowerShell 里建议把 JSON 写进文件再发（避免引号转义问题）：

```powershell
'{"host":"www.baidu.com","port":443}' | Set-Content -Encoding ascii body.json
curl.exe -s -X POST http://localhost:8080/api/v1/probe `
  -H "Content-Type: application/json" --data-binary "@body.json"
```

期望输出（`latencyMs` / `resolvedIp` 随网络变化）：

```json
{"host":"www.baidu.com","port":443,"status":"CONNECTED","latencyMs":16,"resolvedIp":"36.152.44.93","error":null}
```

Linux / macOS 直接用单引号：

```bash
curl -s -X POST http://localhost:8080/api/v1/probe \
  -H 'Content-Type: application/json' \
  -d '{"host":"www.baidu.com","port":443}'
```

---

## 4. 接口说明

### 4.1 单次探测 `POST /api/v1/probe`

请求体：

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `host` | string | 是 | 主机名或字面 IP（IPv6 可用 `[::1]` 或 `::1`） |
| `port` | int | 是 | 1–65535 |
| `timeoutMs` | int | 否 | 连接超时；缺省 2000，上限 10000（超过截断） |

```json
{"host":"127.0.0.1","port":1}
```

```json
{"host":"127.0.0.1","port":1,"status":"REFUSED","latencyMs":9,"resolvedIp":"127.0.0.1","error":"Connection refused: getsockopt"}
```

响应字段：

| 字段 | 说明 |
| --- | --- |
| `host` / `port` | 归一化后的目标（去空白、IPv6 去方括号） |
| `status` | 结果状态，见第 5 节 |
| `latencyMs` | 本次连接耗时（毫秒）；`SKIPPED` 为 0 |
| `resolvedIp` | 实际尝试连接的 IP；DNS 失败或未执行为 `null` |
| `error` | 失败原因的可读描述；成功为 `null` |

### 4.2 批量探测 `POST /api/v1/probes`

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `targets` | array | 是 | 1–20 个目标（上限可配），元素不可为 `null` |
| `targets[].host` / `targets[].port` | string / int | 是 | 规则同单次 |
| `timeoutMs` | int | 否 | 单目标连接超时，缺省 2000、上限 10000 |
| `concurrency` | int | 否 | 批内并发度，缺省 8；超过目标数时自动收敛 |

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

实测响应（4 个目标一次返回，**顺序与请求一致**）：

```json
{"connected":2,"skipped":0,"durationMs":1522,"results":[
  {"host":"www.baidu.com","port":443,"status":"CONNECTED","latencyMs":16,"resolvedIp":"36.152.44.93","error":null},
  {"host":"127.0.0.1","port":22,"status":"REFUSED","latencyMs":14,"resolvedIp":"127.0.0.1","error":"Connection refused: getsockopt"},
  {"host":"10.0.0.1","port":3306,"status":"TIMEOUT","latencyMs":1513,"resolvedIp":"10.0.0.1","error":"connect timed out after 1500ms"},
  {"host":"example.com","port":8080,"status":"CONNECTED","latencyMs":200,"resolvedIp":"104.20.23.154","error":null}
]}
```

| 响应字段 | 说明 |
| --- | --- |
| `connected` | 状态为 `CONNECTED` 的数量 |
| `skipped` | 因预算耗尽/服务繁忙而未执行的数量 |
| `durationMs` | 整批耗时 |
| `results` | 与请求 `targets` **同序**的结果数组（长度 = 目标数，不重复给 `requested`） |

**批量不会因为个别目标失败而整体失败**：失败的、超预算的都会以独立结果返回。

---

## 5. 状态码与结果语义

### 5.1 探测结果 `status`（HTTP 仍是 200）

| `status` | 含义 | 典型原因 |
| --- | --- | --- |
| `CONNECTED` | 三次握手成功 | 端口在监听 |
| `REFUSED` | 端口未开放 | 服务没起（`ConnectException: refused`） |
| `TIMEOUT` | 超时内未完成握手 | 防火墙 DROP、目标过载 |
| `UNREACHABLE` | 网络不可达 | 路由不通、`NoRouteToHostException` |
| `DNS_FAILURE` | 域名解析失败 | 域名不存在 |
| `INVALID_TARGET` | 目标非法 | host 含非法字符、解析到 0 个地址 |
| `SKIPPED` | 批量为该目标没执行 | 预算耗尽、并发满、被中断 |

> 为什么探测失败返回 200：这是**业务结论**，不是请求错误。把「端口没开」包装成 5xx 会让调用方
> 分不清「我的请求错了」和「目标不通」。

### 5.2 HTTP 错误码

| 状态码 | 触发 | 附加头 | 响应体 |
| --- | --- | --- | --- |
| `400` | 参数/JSON 非法 | — | `problem+json`，`detail` 说明原因 |
| `405` | 对 POST 接口发 GET | — | Spring 默认响应 |
| `429` | 频率超限 | `Retry-After`、`X-RateLimit-Scope`、`X-RateLimit-Remaining` | `problem+json` |
| `503` | 并发满（排队等满仍无许可） | `Retry-After: 1` | `problem+json`，含 `maxInflight` |

实际响应示例：

```json
{"detail":"port must be in range 1..65535 but was 70000","status":400,"title":"Bad Request"}
```

```json
{"type":"about:blank","title":"Too Many Requests","status":429,
 "detail":"per-ip rate limit exceeded: 2 req/s per client, retry after 1s","scope":"ip"}
```

```json
{"detail":"server busy: 1 concurrent probes in flight, retry later",
 "status":503,"title":"Service Unavailable","maxInflight":1}
```

---

## 6. 接口文档界面（Knife4j）

| 地址 | 内容 |
| --- | --- |
| `/doc.html` | **Knife4j 界面**（中文、可在线调试、可导出离线文档） |
| `/v3/api-docs` | OpenAPI 3.1 JSON（可直接导入 Postman / Apifox） |
| `/v3/api-docs/swagger-config` | 分组配置，Knife4j 靠它找到文档地址 |

实现上只引入了 `knife4j-openapi3-ui`（纯静态资源，零传递依赖），文档内容仍由 springdoc 生成。
没有用它家的 starter，是因为那个 starter 会拖入 springdoc 2.x，与 Spring Boot 4 不兼容。

文档路径**不计入限流**（否则打开一次文档就把自己的额度打光），排除前缀：
`/doc.html`、`/webjars`、`/v3/api-docs`、`/swagger-ui`、`/actuator`。

---

## 7. 配置项

全部在 `src/main/resources/application.yaml`，启动时可用 `--key=value` 覆盖。
**代码里不留可调数值**：超时、并发、预算、限流参数都在这里。

### 7.1 超时与执行容量

| 配置键 | 默认 | 说明 |
| --- | --- | --- |
| `probe.default-timeout-ms` | `2000` | 请求没传 `timeoutMs` 时的连接超时 |
| `probe.max-timeout-ms` | `10000` | 调用方能传的连接超时上限，超过截断 |
| `probe.limits.max-inflight` | `64` | 全局同时执行的探测数 |
| `probe.limits.max-wait-millis` | `200` | 并发满时最多排队多久再 `503`；`0` = 不排队 |
| `probe.limits.max-targets-per-request` | `20` | 单次批量最多目标数 |
| `probe.limits.default-concurrency` | `8` | 批量未指定 `concurrency` 时的批内并发 |
| `probe.limits.request-deadline` | `10s` | 批量请求总预算，超出标 `SKIPPED` |
| `probe.engine.min-timeout-ms` | `1` | 引擎防御下限（避免 0 = 永不超时） |
| `probe.engine.max-timeout-ms` | `60000` | 引擎防御上限 |

### 7.2 限流

| 配置键 | 默认 | 说明 |
| --- | --- | --- |
| `probe.ratelimit.enabled` | `true` | 总开关 |
| `probe.ratelimit.qps-per-ip` | `10` | 每 IP 稳态速率（令牌/秒） |
| `probe.ratelimit.burst-per-ip` | `20` | 每 IP 桶容量（瞬时突发） |
| `probe.ratelimit.global-qps` | `200` | 全服务稳态速率 |
| `probe.ratelimit.global-burst` | `400` | 全局桶容量 |
| `probe.ratelimit.trust-forwarded-for` | `false` | 是否信任 `X-Forwarded-For`（**可伪造**，仅可信代理后开启） |
| `probe.ratelimit.max-tracked-ips` | `10000` | 最多跟踪多少 IP，满了新 IP 直接拒（保护内存） |
| `probe.ratelimit.idle-ttl` | `10m` | 满桶空闲多久后回收 |
| `probe.ratelimit.clean-interval-requests` | `1000` | 每 N 次请求顺带清理空闲桶（不另开线程） |

### 7.3 覆盖示例

```bash
java -jar target/tcp-probe-service-0.0.1-SNAPSHOT.jar \
  --server.port=9090 \
  --probe.limits.max-inflight=8 \
  --probe.limits.max-wait-millis=100 \
  --probe.ratelimit.qps-per-ip=2
```

Windows PowerShell 里把续行符 `\` 换成反引号 `` ` ``，或者干脆写成一行：

```powershell
java -jar target/tcp-probe-service-0.0.1-SNAPSHOT.jar --server.port=9090 --probe.limits.max-inflight=8 --probe.ratelimit.qps-per-ip=2
```

非法配置会**启动即失败**（不是等第一个请求才炸）：

```
APPLICATION FAILED TO START
Failed to bind properties under 'probe.engine' to ProbeProperties$Engine:
Reason: java.lang.IllegalArgumentException: max-timeout-ms (100) must be >= min-timeout-ms (500)
```

---

## 8. 时间参数与最坏耗时

| 参数 | 作用 |
| --- | --- |
| `queue`（≤200ms） | 并发满时排队等执行许可，等不到才 `503` |
| `timeoutMs`（≤10000ms） | **只表示连接超时**，不含排队 |
| `request-deadline`（10s） | 批量整批预算，所有目标共享 |

| 场景 | 最坏耗时 |
| --- | --- |
| 单次 | `200ms + 10s ≈ 10.2s` |
| 批量 | `10s`（到点未完成的目标标 `SKIPPED`） |
| 被限流 | 立即返回（不排队） |

实测：20 个不可达目标、每个 `timeoutMs=10000`，整批 **10.3s 返回**（1 个 `TIMEOUT` + 19 个 `SKIPPED`），
而不是串行的 `20 × 10s`。

---

## 9. 项目结构

```
src/main/java/com/yueyou/probe
├── TcpProbeServiceApplication.java   启动类（@SpringBootApplication + @ConfigurationPropertiesScan）
├── config/                           所有配置对象
│   ├── ProbeProperties.java          probe.*（超时 / limits / engine，含校验）
│   ├── RateLimitProperties.java      probe.ratelimit.*
│   ├── ClockConfig.java              Clock bean（限流器注入，测试可换假时钟）
│   └── OpenApiConfig.java            OpenAPI 元信息
├── controller/                       HTTP 边界：取参、调服务、转 DTO
│   ├── ProbeController.java          两个 POST 入口
│   └── ApiExceptionHandler.java      400 / 503
├── dto/                              HTTP 契约（record + @Schema 示例）
├── domain/                           值对象与枚举（零框架依赖）
│   ├── ProbeTarget.java              归一化 + 校验（host/port 唯一规则来源）
│   ├── ProbeStatus.java              7 种状态
│   └── ProbeResult.java              结果 + 工厂方法
├── service/                          接口 + 规则 + 异常
│   ├── ProbeService.java             单目标编排接口
│   ├── ProbeBatchService.java        批量编排接口
│   ├── TcpProbe.java                 探测能力接口
│   ├── ProbeTimeouts.java            超时规则
│   ├── ServerBusyException.java      并发满 → 503
│   └── impl/                         所有实现（@Service）
│       ├── ProbeServiceImpl.java         信号量闸门 + 有上界的排队
│       ├── ProbeBatchServiceImpl.java    虚拟线程 + 批内并发 + 预算
│       └── TcpProbeImpl.java             JDK Socket 探测（内含 SocketFactory 接缝）
└── ratelimit/                        限流（横切，Filter 层）
    ├── RateLimitFilter.java          429 + Retry-After + X-RateLimit-*
    ├── IpRateLimiter.java            每 IP 一个令牌桶（ConcurrentHashMap）
    ├── GlobalRateLimiter.java        全局单桶
    ├── TokenBucket.java              令牌桶算法（惰性补充、单桶锁）
    └── Decision.java                 判定结果
```

分层依赖：`controller → service（接口）→ service.impl（实现）→ domain`；
`ratelimit` 只依赖 `config` 与 Spring Web；`config` 不被任何业务包反向依赖。

---

## 10. 测试

```bash
mvn test
```

当前 **77 个用例全部通过**，按标签分四档：

| 标签 | 数量 | 内容 | 是否有网络 |
| --- | --- | --- | --- |
| `stub` | 57 | 引擎异常映射、闸门/排队、批量调度、HTTP 契约、限流、配置绑定 | 无 |
| `real` | 7 | 真实 socket（本机 `ServerSocket` 靶子） | 本机回环 |
| `real` + `online` | 1 | 真实域名解析 | 公网 DNS（不通会 SKIP） |
| `e2e` | 12 | 真 Tomcat + 真 HTTP 客户端，含 Knife4j 页面、OpenAPI 示例 | 本机 |

常用命令：

```bash
mvn test -Dgroups=stub                        # 只跑无网络的用例（CI 友好）
mvn test -Dgroups=real                        # 只跑真实 socket
mvn test -Dtest=ProbeServiceTest              # 单个测试类
mvn test -Dtest=ProbeServiceTest#doesNotQueueWhenWaitBudgetIsZero   # 单个方法
```

测试矩阵（摘要）：

| 测试类 | 用例数 | 覆盖内容 |
| --- | --- | --- |
| `ProbeControllerContractTest` | 6 | 单次 JSON 契约、默认超时、上限截断、`timeoutMs=0→400`、并发满 `503` |
| `ProbeControllerBatchContractTest` | 7 | 批量保序、汇总字段、超目标上限 `400`、空数组 `400` |
| `ProbeHttpEndToEndTest` | 12 | 真 HTTP：连通/拒绝/400/405、Knife4j 页面、OpenAPI 字段示例 |
| `ProbeServiceTest` | 9 | 排队上限、预算内拿到许可、`max-wait=0` 立即拒、中断还原、许可归还 |
| `ProbeBatchServiceTest` | 5 | 结果保序、批内并发、预算耗尽 → `SKIPPED` |
| `TcpProbeImplStubTest` | 7 | 异常 → 状态映射（refused/timeout/no-route/其它 IO/建 socket 失败） |
| `TcpProbeImplRealTest` / `OnlineTest` | 7 + 1 | 真实连接、DNS、非正超时不挂死 |
| `IpRateLimiterTest` / `GlobalRateLimiterTest` | 8 + 4 | 令牌补充、突发、容量上限、空闲回收、`Retry-After` |
| `RateLimitFilterTest` | 6 | IP/全局两层顺序、429 头、文档路径不计配额 |
| `ProbePropertiesTest` / `RateLimitPropertiesTest` | 3 + 2 | 默认值被钉死（与 README 第 7 节一致）、非法配置启动失败 |

---

## 11. 手工验证清单

按顺序做一遍，能覆盖所有关键行为。以下命令默认服务在 `8080`。

### ① 文档界面

```bash
curl -s -o /dev/null -w "%{http_code}\n" http://localhost:8080/doc.html          # 200
curl -s -o /dev/null -w "%{http_code}\n" http://localhost:8080/v3/api-docs       # 200
```

### ② 连通 / 拒绝 / 超时

```bash
curl -s -X POST http://localhost:8080/api/v1/probe -H 'Content-Type: application/json' \
  -d '{"host":"www.baidu.com","port":443}'        # status=CONNECTED
curl -s -X POST http://localhost:8080/api/v1/probe -H 'Content-Type: application/json' \
  -d '{"host":"127.0.0.1","port":1}'              # status=REFUSED
```

### ③ 批量（4 个目标）

```bash
curl -s -X POST http://localhost:8080/api/v1/probes -H 'Content-Type: application/json' \
  -d '{"targets":[{"host":"www.baidu.com","port":443},{"host":"127.0.0.1","port":22},{"host":"10.0.0.1","port":3306},{"host":"example.com","port":8080}],"timeoutMs":1500,"concurrency":4}'
```

预期：`connected` + `skipped` + `durationMs` + 4 条 `results`，顺序与请求一致。

### ④ 参数非法 → 400

```bash
curl -s -o /dev/null -w "%{http_code}\n" -X POST http://localhost:8080/api/v1/probe \
  -H 'Content-Type: application/json' -d '{"host":"127.0.0.1","port":70000}'      # 400
```

### ⑤ 方法不对 → 405

```bash
curl -s -o /dev/null -w "%{http_code}\n" http://localhost:8080/api/v1/probe      # 405
```

### ⑥ 限流 → 429（把配额调小重启）

```bash
java -jar target/tcp-probe-service-0.0.1-SNAPSHOT.jar \
  --probe.ratelimit.qps-per-ip=2 --probe.ratelimit.burst-per-ip=2
```

连打 4 次：`200 200 429 429`，429 带 `Retry-After` 与 `X-RateLimit-Scope: ip`。

### ⑦ 并发满 → 503（排队 0ms，便于复现）

```bash
java -jar target/tcp-probe-service-0.0.1-SNAPSHOT.jar \
  --probe.limits.max-inflight=1 --probe.limits.max-wait-millis=0
```

同时发两个探测不可达 IP 的请求，第二个返回 `503` + `Retry-After: 1`。

把 `--probe.limits.max-wait-millis=200`（默认）再试：第二个请求会**先等**再决定，
若期间许可释放则成功，否则 200ms 后 `503`。

---

## 12. 关键设计取舍

| 问题 | 选择 | 理由 |
| --- | --- | --- |
| 探测失败返回什么 | `200` + `status` | 业务结论，不是请求错误；调用方按 `status` 决策 |
| 并发控制 | `Semaphore` + 有上界排队 | 线程池的无界队列只是把压力藏起来；`tryAcquire(200ms)` 语义明确 |
| 批量并发 | 虚拟线程 + 批内信号量 | 探测是阻塞 IO，虚拟线程便宜；真正上限由信号量决定 |
| 批量兜底 | `request-deadline` + `SKIPPED` | 保证接口不会因个别慢目标挂到分钟级 |
| 限流 | 自研令牌桶（2 个类 ~80 行） | 不引 Guava/Resilience4j；算法可解释、可单测 |
| 限流位置 | `Filter`（MVC 之前） | 路径写错、参数非法的请求也应消耗配额 |
| 文档界面 | Knife4j UI（只加静态资源） | 中文界面 + 在线调试；不引 starter 避免 springdoc 2.x 冲突 |
| 配置校验 | record 紧凑构造器 | 配置写错**启动即失败**，不等到第一次请求 |
| 探测库 | 无，只用 JDK `Socket` | 题目要求；也便于讲清三次握手、DNS、超时 |

---

## 13. 已知限制

1. **单机内存状态**：限流桶与在途计数都在本机内存，多实例部署时是"每实例限流"，不是全局；
2. **不做应用层探测**：只完成 TCP 握手，不判断对端协议是否正确（如 TLS 端口不握手）；
3. **不做端口扫描**：批量上限 20，且每 IP 有限流，不适合当扫描器用；
4. **排队占用调用线程**：单次接口排队期间占用一个 Tomcat 线程；排队上限设成秒级时需要改异步模型；
5. **信任 `X-Forwarded-For` 需谨慎**：默认关闭，只有部署在可信代理之后才应打开。

---

## 14. 依赖说明

```bash
mvn dependency:tree
```

| 依赖 | 用途 |
| --- | --- |
| `spring-boot-starter-web` | Spring MVC + 内嵌 Tomcat |
| `spring-boot-starter` | 核心容器、配置绑定 |
| `springdoc-openapi-starter-webmvc-ui:3.2.1` | 生成 `/v3/api-docs`（Boot 4 需 springdoc 3.x） |
| `knife4j-openapi3-ui:4.5.0` | `/doc.html` 静态界面（零传递依赖） |
| `lombok`（`provided`） | 仅 `@Slf4j` / `@RequiredArgsConstructor`，不进 jar |
| `spring-boot-starter-test` | JUnit 5 + AssertJ + MockMvc |

没有：Guava、Netty、OkHttp、Resilience4j、任何 TCP/Ping 探测库、数据库、Redis。
