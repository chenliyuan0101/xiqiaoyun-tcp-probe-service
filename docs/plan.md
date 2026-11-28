# 简易 TCP 连接探测服务 —— 实施计划

> 依据：`docs/犀思云-试题.pdf`（北京悦游信息技术有限公司招聘作业）
> 代码仓库：本仓库 `tcp-probe-service`（已有 Spring Boot 骨架）
> 本文档是内部实施计划，与试题原件一同放在 `docs/` 下，不作为交付正文（对外交付以 `README.md` 为入口）。
> 当前进展与实现细节见 [implementation.md](implementation.md)。

---

## 1. 题目拆解与得分策略

| 试题原话 | 拆解出的硬性要求 | 对应设计决策 |
| --- | --- | --- |
| 开发一个 HTTP 接口服务，对外提供接口 | 必须有可调用的 HTTP API | Spring MVC + JSON，接口带版本号 `/api/v1` |
| 接收探测任务 | 请求体描述探测目标 | `POST /api/v1/probes`，批量目标 + 超时参数 |
| 后台对指定目标做连通性探测 | 探测不能阻塞调用方太久，服务端要有执行侧治理 | 虚拟线程池 + 并发闸门（Semaphore），请求级 deadline |
| 返回探测结果 | 结构化结果，失败也要有结果 | 逐目标 `status / latencyMs / error`，失败不抛 500 |
| 支持批量探测 | 一次多个目标，顺序稳定，单点失败不影响整批 | 结果数组与入参顺序一一对应，单目标异常隔离 |
| 简单的限流 | 有明确的限流维度与拒绝语义 | 自研令牌桶（按来源 IP）+ 全局在途探测数上限，429 + `Retry-After` |
| 不要使用第三方封装好的探测组件 | 探测动作自己写 | 只用 JDK `Socket` / `SocketChannel`，不引 Netty、OkHttp、commons-net、任何 ping/tcp-probe 库 |
| 3 天、核心稳定、代码整洁 | 范围要克制 | 无数据库、无鉴权、无前端；单机内存态，P2 项一律可砍 |
| 提交 Git 仓库 + README，拉下来就能启动验证 | 可复现性 | README 含 5 分钟快速开始 + `verify` 脚本一键验证 |

**评分维度 → 我们的着力点**：工程习惯（分层、异常、日志、配置外置）、项目完整性（编译/测试/脚本/文档闭环）、需求理解（契约先行、边界写清）、逻辑缜密（超时预算、时钟、并发安全、错误分类）、文档能力（README + 本文档 + 接口示例）。

---

## 2. 范围边界

**做（P0）**
- 批量 TCP 连通性探测（自研，基于 JDK Socket）
- HTTP API：提交探测、查询单次结果（异步任务模型）
- 限流：按 IP 的 QPS 限制 + 全局并发探测数限制
- 输入校验、统一错误响应、结构化日志、基础指标
- 单元测试 + 集成测试 + 一键验证脚本 + README

**不做（明确写出，避免"没做完"的印象）**
- 用户体系/鉴权、配额计费、探测历史持久化（不接 DB）
- 分布式调度、多实例共享限流（单机令牌桶，README 里说明扩展点）
- ICMP ping、Traceroute、应用层协议探测（HTTP/DB 握手）
- 前端页面

---

## 3. 现状与技术基线

| 项 | 现状 | 结论 |
| --- | --- | --- |
| JDK | 21.0.12（`JAVA_HOME=D:\java compiler\jdk21`） | 可用虚拟线程，`java.version=21` 保持 |
| Maven | 3.9.11（`D:\maven\apache-maven-3.9.11`） | 直接用本地 `mvn`，`mvnw` 保留但不必依赖 |
| 骨架 | `spring-boot-starter-parent:4.2.0`，仅 `spring-boot-starter`，一个空 `Application` 类，`application.yaml` 只有应用名 | 需补 web / validation / test 依赖 |
| 端口/上下文 | 未配置 | 固定 `server.port=8080`，README 说明可用 `--server.port` 覆盖 |
| 本地 m2 | 已有 `starter-web`/`starter-validation`/`starter-actuator` 的 4.0.x–4.1.1，但 **4.2.0 的 web 依赖未见缓存**；`jackson3`(`tools.jackson`) 已在本地 | 详见风险 R1 |

**依赖新增（尽量少）**
- `spring-boot-starter-web`（MVC + Jackson）
- `spring-boot-starter-validation`（`@Valid` / `jakarta.validation`）
- `spring-boot-starter-actuator`（`/actuator/health`，可选 P1）
- `spring-boot-starter-test`（已有，含 JUnit 5 / MockMvc / AssertJ）

**明确不引入**：Guava（限流自己写 30 行）、Resilience4j、Netty、OkHttp、commons-net、任何 `ping`/`tcp` 探测封装库。Lombok 只在 `@Slf4j` / `@RequiredArgsConstructor` 上使用（值对象仍是 `record`，不用 `@Data`）。

**Boot 4 注意点**：Jackson 3 的包名是 `tools.jackson.*`（注解仍在 `com.fasterxml.jackson.annotation`），自定义序列化/`ObjectMapper` 配置不要照抄 Boot 3 的 `com.fasterxml.jackson.databind` 路径；Boot 4 的自定义配置项前缀也需对照 4.x 文档确认，不臆造。

---

## 4. 接口契约（先定契约再写代码）

### 4.1 提交探测任务（主接口，异步）

```
POST /api/v1/probes
Content-Type: application/json
```

```json
{
  "targets": [
    { "host": "example.com", "port": 443 },
    { "host": "10.0.0.12", "port": 6379 }
  ],
  "timeoutMs": 2000,
  "concurrency": 8
}
```

- `targets`：1..20 个（可配），`host` 支持域名或字面 IP，`port` 1..65535
- `timeoutMs`：单目标连接超时，默认 2000，范围 100..10000（服务端上限优先）
- `concurrency`：本批内并发度，默认 8，不超过服务端上限

响应 `202 Accepted`：

```json
{
  "probeId": "6f1c2a8e-...",
  "status": "PENDING",
  "targetCount": 2,
  "submittedAt": "2026-11-27T13:05:00Z",
  "pollUrl": "/api/v1/probes/6f1c2a8e-..."
}
```

### 4.2 查询结果

```
GET /api/v1/probes/{probeId}
```

```json
{
  "probeId": "6f1c2a8e-...",
  "status": "COMPLETED",
  "submittedAt": "2026-11-27T13:05:00Z",
  "completedAt": "2026-11-27T13:05:02Z",
  "results": [
    {
      "host": "example.com", "port": 443,
      "status": "CONNECTED", "latencyMs": 37,
      "resolvedIp": "93.184.216.34", "error": null
    },
    {
      "host": "10.0.0.12", "port": 6379,
      "status": "TIMEOUT", "latencyMs": 2000,
      "resolvedIp": null, "error": "connect timed out"
    }
  ]
}
```

- 任务状态：`PENDING → RUNNING → COMPLETED / PARTIAL(取消或内部错误)`
- 任务保留：内存 `Map` + TTL（默认 10 分钟）+ 容量上限（默认 1000），过期清理用定时任务；均写进配置与 README

### 4.3 探测结果枚举（错误语义要能区分"为什么不通"）

| status | 含义 | 触发条件 |
| --- | --- | --- |
| `CONNECTED` | TCP 三次握手成功 | `Socket.connect` 正常返回 |
| `REFUSED` | 端口可达但拒绝 | `ConnectException: Connection refused` |
| `TIMEOUT` | 连接超时 | `SocketTimeoutException` |
| `UNREACHABLE` | 网络不可达/无路由/被防火墙静默丢弃以外的明确错误 | `NoRouteToHostException`、`SocketException` |
| `DNS_FAILURE` | 域名解析失败 | `UnknownHostException` |
| `INVALID_TARGET` | 目标本身非法 | 校验期未拦截到的兜底（如 host 解析为 0 个地址） |
| `SKIPPED` | 因限流/并发闸门未执行 | 批量中部分被丢弃 |

**关键约定**：探测"不通"是**正常业务结果**，HTTP 200/202 返回；4xx 只用于请求本身非法，5xx 只用于服务端自身故障。这个区分要在 README 里写一句，面试也一定问。

### 4.4 错误响应（统一 RFC 9457 `ProblemDetail`）

```json
{
  "type": "about:blank",
  "title": "Bad Request",
  "status": 400,
  "detail": "targets[1].port: must be between 1 and 65535",
  "instance": "/api/v1/probes"
}
```

### 4.5 限流响应

`429 Too Many Requests` + `Retry-After: 1`（秒）+（可选）`X-RateLimit-Limit` / `X-RateLimit-Remaining`。

---

## 5. 核心实现设计

### 5.1 探测引擎（自研，这是评分核心）

```
resolve(host) → List<InetAddress>   // InetAddress.getAllByName，失败 → DNS_FAILURE
for ip in addresses:                // 逐个尝试，命中即返回
    socket = new Socket()
    socket.connect(new InetSocketAddress(ip, port), timeoutMs)
    latency = System.nanoTime() - start
finally: socket.close()
```

要点：
- **绝不用 `Runtime.exec("ping")` 或 shell 调用**——既违反"不要第三方封装"，也有注入风险；探测纯 JDK Socket。
- **DNS 与连接分离**：先解析出 IP 并记录 `resolvedIp`，超时预算只覆盖 `connect`，避免 DNS 卡死把整个批次拖住（解析设独立短超时，用同一批的 `timeoutMs` 上限兜底）。
- **时钟用 `System.nanoTime()`** 算耗时（`currentTimeMillis` 会被系统校时影响），对外时间戳用 `Clock` 注入便于测试。
- **资源释放**：try-with-resources；不读不写数据，握手成功即关闭（探测语义 = 端口可建立 TCP 连接）。
- **单目标异常隔离**：异常 → 对应结果里的 `error` 字段，整批继续。
- **结果顺序**：以入参索引写回数组，保证"第 i 个结果对应第 i 个目标"。
- **超时预算**：`timeoutMs` 单目标上限 + 请求级总预算（`targets.size * timeoutMs` 上界），超过则剩余目标标 `SKIPPED`，保证接口不会被拖到分钟级。

### 5.2 并发模型

- `Executors.newVirtualThreadPerTaskExecutor()`（JDK 21）执行单目标探测，避免线程池排队导致"超时假象"。
- **并发闸门**：全局 `Semaphore(maxInflightProbes, true)`（默认 64），拿不到令牌的任务快速失败为 `SKIPPED`（或按配置短暂等待），防止批量请求把连接数打爆、也防止本机把文件描述符耗尽。
- 每批的 `concurrency` 用第二个 Semaphore 限制（批内并发 ≤ `min(请求值, 服务端上限)`）。
- 提交任务的 executor 与执行探测的 executor 分离：HTTP 线程只做校验 + 入队，`202` 立即返回。

### 5.3 限流（自研令牌桶，两个维度）

1. **请求级**：每来源 IP 每秒 N 次（默认 10，`burst` 默认 20），惰性补充：
   `tokens = min(capacity, tokens + (now - lastRefill) * rate)`，用 `AtomicReference` 或 `synchronized` 的 `Bucket` 对象 + `ConcurrentHashMap<String, Bucket>`。
2. **并发级**：全局在途探测数（Semaphore，默认 64）——这是"保护下游"的另一半，单靠 QPS 不够。

细节：桶数量上限 + LRU/定时清理防止 `Map` 无限增长（探测工具会被扫描）；`Clock` 可注入，测试用假时钟验证边界（刚好耗尽、刚好恢复）；IP 取值优先 `X-Forwarded-For` 首段，但**默认关闭**（信任边界写进 README，防止伪造头绕过限流）。

### 5.4 输入校验与安全

- `host`：长度 ≤ 253，正则限制为 `[A-Za-z0-9.\-:\[\]]`（支持 IPv6 字面量），拒绝空白/控制字符/`/`。
- `port`：1..65535；`targets` 非空、≤ 20；`timeoutMs`、`concurrency` 有上下界。
- 请求体大小上限（`spring.servlet.multipart` 不涉及，用 `server.max-http-request-header-size` + 校验条数即可）。
- **SSRF 说明**：本服务定位是内网运维工具，默认可探测任意地址；但要提供开关 `probe.allow-private-network`（默认 `true`，设为 `false` 时拒绝回环/私网/链路本地地址）——体现"想过这个问题"，也方便复用。
- 全局异常处理：`@RestControllerAdvice` → `ProblemDetail`；不把堆栈回给调用方，只回 `traceId`。

### 5.5 可观测性

- 日志：`probeId`、`target`、`status`、`latencyMs`、`clientIp` 一条一行（key=value 便于 grep）；启动/关闭打 banner 级信息；**限流拒绝**单独 WARN。
- 指标（P1，actuator + Micrometer）：`probe_total{status}`、`probe_duration_seconds`、`probe_inflight`、`ratelimit_rejected_total`。
- 优雅停机：`@PreDestroy` 关闭 executor 并等待在途任务（`awaitTermination(5s)`），不产生"连接被掐断"的假超时。

### 5.6 配置项（全部外置，`application.yaml` + 环境变量覆盖）

```yaml
probe:
  default-timeout-ms: 2000
  max-timeout-ms: 10000
  max-targets-per-request: 20
  max-inflight: 64
  default-concurrency: 8
  allow-private-network: true
  task-ttl: 10m
  max-tasks: 1000
ratelimit:
  enabled: true
  qps-per-ip: 10
  burst-per-ip: 20
  trust-forwarded-for: false
server:
  port: 8080
  shutdown: graceful
```

### 5.7 代码结构

实际采用分层目录（已按此落地）：

```
com.yueyou.probe
├── controller/     ProbeController、ApiExceptionHandler（HTTP 边界，只做校验/编解码）
├── dto/            请求与响应对象（record），如 ProbeRequest、ProbeResponse
├── domain/         ProbeTarget、ProbeStatus、ProbeResult（值对象与枚举，不依赖框架）
├── service/        TcpProbe（探测接口）、ProbeBatchService（批量调度 + 并发闸门）
├── service/impl/   SocketTcpProbe（JDK Socket 自研实现，@Service）
├── ratelimit/      TokenBucket、RateLimitFilter（自研令牌桶）
├── task/           ProbeTaskStore（内存 + TTL 清理）
├── config/         ProbeProperties、ExecutorConfig、WebConfig
└── support/        通用工具（当前仅 test 作用域的测试报告器）
```

分层依赖方向：`controller → service → domain`，`service/impl` 只依赖 `domain`；`domain` 不允许反向依赖任何上层包，也不引入 Spring 注解。

规范：构造器注入、`final` 字段、`record` 做 DTO、Lombok 仅用于消样板（不用于数据类）、无静态可变状态（除常量）、异常不吞（要么处理要么带上下文抛出）。

---

## 6. 测试计划

测试分三条线，各自用 JUnit `@Tag` 标记，默认 `mvn test` 全部跑：

| 分类 | 含义 | 标记 | 现状 |
| --- | --- | --- | --- |
| **真实连接** | 真的建 socket：本地 `ServerSocket`、关闭的端口、真实域名 `www.baidu.com:443`、TEST-NET 不可达地址 | `@Tag("real")` | 8 个 |
| **Stub 虚拟** | 注入受控 socket / 桩服务，不碰网络，穷举"异常 → 状态"映射与边界条件 | `@Tag("stub")` | 11 个 |
| **真实 HTTP 端到端** | 起真 Tomcat（随机端口）+ JDK `HttpClient`，验证报文与状态码 | `@Tag("e2e")` | 6 个 |

```powershell
mvn test                       # 全量 25 个
mvn test -Dgroups=real         # 只跑真实连接
mvn test -Dgroups=stub         # 只跑虚拟测试
mvn test -Dgroups=e2e          # 只跑真实 HTTP 端到端
mvn test -DexcludedGroups=online   # 排除依赖公网的用例
```

每个行为只在一层测一次（避免重复覆盖）：

| 分类 | 内容 |
| --- | --- |
| 真实·引擎 | 监听端口 → `CONNECTED`（IP 与 `localhost` 两种写法）；关闭端口 → `REFUSED`；`192.0.2.1` → 超时且不超预算；`.invalid` → `DNS_FAILURE`；目标归一化与非法输入构造期即失败 |
| 真实·公网 | 仅保留一条：`www.baidu.com:443` → `CONNECTED` 且记录解析 IP（证明 DNS 公网链路） |
| 虚拟·引擎 | 通过 `SocketFactory` 注入受控 socket：`ConnectException(refused)`→`REFUSED`、非 refused 的 `ConnectException`→`UNREACHABLE`、`SocketTimeoutException`→`TIMEOUT`、`NoRouteToHostException`→`UNREACHABLE`、其它 `IOException`→`UNREACHABLE`、socket 创建失败→`UNREACHABLE`、失败路径也必须 `close()` |
| 虚拟·Web | 只测 HTTP 层观测不到的两件事：JSON 字段契约、超时默认值与上限截断（需捕获传入的 `Duration`） |
| 端到端·HTTP | 状态码与报文的唯一归属层：200 + `CONNECTED`/`REFUSED`、400 端口越界/非数字/缺 host/非法字符、`Content-Type` 校验 |
| 限流·L1（已完成） | 假时钟：连续 N+1 次第 N+1 次被拒；等待后恢复；IP 隔离；桶清理；全局桶兜底 |
| 限流·L2（已完成） | `Semaphore` 占满后 `503` 且立即返回；异常/正常路径均归还许可 |
| 脚本验证（待做） | `verify.ps1` / `verify.sh`：起 jar → 打 3 个目标 → 断言 JSON → 打印 PASS/FAIL（供人工/CI 用） |

测试原则：真实用例证明"确实连得上/确实被拒绝"，虚拟用例证明"每种失败都被归到正确状态且资源不泄漏"，端到端用例证明"调用方实际收到的报文正确"；三者互补但不重复。不 mock 被测对象内部实现，只注入受控的协作者（时钟、socket 工厂）。

---

## 7. 三天排期

### Day 1 —— 骨架跑通 + 探测引擎（最关键的 60%）

| 序 | 任务 | 产出 | 验收 |
| --- | --- | --- | --- |
| 1.1 | 补依赖，`mvn -q compile` 通过 | `pom.xml` | 编译成功（R1 先解决） |
| 1.2 | 领域模型 + `ProbeStatus` + 异常→状态映射 | `domain/` | 映射表单测通过 |
| 1.3 | `SocketTcpProbeEngine`：DNS 分离、超时、`nanoTime` 计时、资源释放 | `probe/` | 本机 `ServerSocket` 靶子 3 种结果正确 |
| 1.4 | 批量调度：虚拟线程 + 双 Semaphore + 结果保序 + 请求级预算 | `ProbeExecutor` | 20 目标 × 2s 超时不被无限拖长 |
| 1.5 | 单测：探测引擎 + 映射 | `src/test` | `mvn test` 绿 |

### Day 2 —— API + 限流 + 错误处理

| 序 | 任务 | 产出 | 验收 |
| --- | --- | --- | --- |
| 2.1 | 令牌桶 + 过滤器（429/`Retry-After`）+ IP 解析策略 | `ratelimit/` | 假时钟单测；curl 第 11 次 429 |
| 2.2 | `POST /api/v1/probes`、`GET /api/v1/probes/{id}` | `api/` | curl 全流程通 |
| 2.3 | 任务存储 + TTL 清理 + 容量上限 | `task/` | 过期任务 404 |
| 2.4 | `ProblemDetail` 统一异常 + 校验注解 | `ApiExceptionHandler` | 非法 port 返回 400 且 detail 可读 |
| 2.5 | 配置外置 + 优雅停机 + 日志埋点 | `config/` | 改配置无需改代码 |
| 2.6 | MockMvc 测试 | `src/test` | 覆盖 202/200/400/429 |

### Day 3 —— 验证、文档、压测、收尾

| 序 | 任务 | 产出 | 验收 |
| --- | --- | --- | --- |
| 3.1 | `verify.ps1` / `verify.sh` 一键验证 | `scripts/` | 干净环境 clone → 一条命令 PASS |
| 3.2 | README：5 分钟快速开始、接口文档、错误语义表、限流说明、设计取舍、已知限制 | `README.md` | 陌生人照着能跑通 |
| 3.3 | 小压测（`hey`/`ab` 或自写循环）：确认限流生效、无连接泄漏（`netstat` 计数稳定） | 压测记录 | 100 QPS 下不符预期则调阈值 |
| 3.4 | 代码走查：命名、日志级别、异常吞没、配置硬编码、`TODO` 清零 | diff | 自查清单全部勾掉 |
| 3.5 | Git 提交整理（按 1.1–3.4 拆提交，写清 commit message）+ push | 远程仓库 | 链接可访问，`main` 可构建 |

**时间冗余**：Day 1 若被依赖/Boot 4 兼容卡住，砍掉 actuator 与指标（P1），保 API + 限流 + 测试；P2（异步任务改同步、多 IP 探测、历史查询）一律不做。

---

## 8. 交付物清单 / DoD

- [ ] `mvn -q clean verify` 通过（编译 + 全部测试）
- [ ] `POST /api/v1/probes` → `202`，`GET` 轮询拿到逐目标结果
- [ ] 可连通 / 端口拒绝 / 超时 / DNS 失败 四类结果均能复现
- [ ] 限流生效：超阈值返回 `429` + `Retry-After`，且不影响已提交任务
- [ ] 批量 20 目标、单目标 2s 超时场景下，接口响应时间可控（不出现"整批等满 40s"）
- [ ] 无第三方探测库（`mvn dependency:tree` 可自证）
- [ ] README 含：启动命令、curl 示例、配置表、设计取舍、已知限制
- [ ] `verify` 脚本一条命令输出 PASS/FAIL
- [ ] Git 仓库公开可访问，`main` 分支 HEAD 即最新可运行版本

---

## 9. 风险与应对

| ID | 风险 | 影响 | 应对 |
| --- | --- | --- | --- |
| R1 | `spring-boot-starter-parent:4.2.0` 的 web 依赖未在本机 m2 缓存，且当前 shell 下 TLS 拉取 Maven Central 失败（schannel 凭证错误） | Day 1 卡在编译 | ①优先让 IDE 的 Maven 走代理/镜像下载；②配 `~/.m2/settings.xml` 阿里云镜像（`https://maven.aliyun.com/repository/public`，TCP 已通）；③仍不行则 parent 降到本地已缓存的 `4.1.1`/`4.0.8`（业务代码不受影响，README 注明）。**不因此改动框架选型** |
| R2 | Boot 4 / Jackson 3 与 Boot 3 示例代码不兼容（包名 `tools.jackson`） | 编译报错、浪费半天 | 只用最基础的 `@RestController`/`record`/`ObjectMapper` 能力；遇到不确定 API 先查本地 jar 再写，不凭记忆 |
| R3 | 超时用例依赖不可路由地址，结果随网络环境变化（有的网络直接 `REFUSED`） | 测试不稳定 | 用 `@EnabledIfEnvironmentVariable` 条件跳过 + 断言"任一非 CONNECTED 状态"，不写死 `TIMEOUT` |
| R4 | 限流用内存 `Map`，多实例下失准 | 面试追问点 | README 明确单机定位，给出扩展路径（Redis 令牌桶 / 网关层限流），不假装支持集群 |
| R5 | 探测本机私网地址触发安全审查 | 演示受阻 | `allow-private-network` 开关 + README 声明用途与边界 |
| R6 | 3 天时间不够导致半成品 | 交付失败 | 严格 P0/P1/P2 分级，P1 可砍；Day 2 结束前必须有一个"能跑通全流程"的版本，Day 3 只做加固与文档 |

---

## 10. 待确认（不影响开工，可边做边定）

1. **接口形态**：主接口用异步任务（`202` + 轮询，贴合"后台探测"），还是同步批量（一次返回，最易验证）？当前计划取异步为主，若你更看重"一条 curl 出结果"，我改成同步为主、异步作 P1。
2. **交付仓库**：是推到你的个人 GitHub，还是先本地 `git init` 由你决定远程？仓库是否允许公开（README 含内网地址示例）。
3. **依赖策略**：是否接受把 parent 降到 `4.1.1` 以规避 R1（代价是版本不是骨架默认值）。
4. **是否要 `/actuator` 与 Micrometer 指标**（P1，会增加依赖与一点配置复杂度）。
