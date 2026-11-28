# 项目结构说明

> 面向"要在这个仓库里改点东西"的人：目录怎么分、依赖往哪走、一次请求经过哪些类、改某个功能要动哪些文件。
> 其他文档：[implementation.md](implementation.md)（设计与取舍）｜ [data-model.md](data-model.md)（字段契约）｜ [rate-limit.md](rate-limit.md)（限流）｜ [plan.md](plan.md)（实施计划）

---

## 1. 一句话

一个 Spring Boot 单体，**五层**：HTTP 入口（`controller`）→ 报文模型（`dto`）→ 业务编排（`service`）→ 领域模型（`domain`）→ 探测实现（`service.impl`）；
限流（`ratelimit`）作为横切关注点挂在最前面。

---

## 2. 目录树

```
tcp-probe-service/
├── pom.xml                      Spring Boot 4.2.0 / Java 21 / 8 个直接依赖（Lombok 仅编译期）
├── mvnw / mvnw.cmd              Maven Wrapper（本机已装 3.9.11，可不用）
├── docs/                        文档（见第 10 节）
├── src/main/resources/
│   └── application.yaml         全部可调参数（端口、超时、闸门、限流）
├── src/main/java/com/yueyou/probe/
│   ├── TcpProbeServiceApplication.java     启动类（@SpringBootApplication + @ConfigurationPropertiesScan）
│   ├── config/                              配置：properties + 两个 @Configuration
│   │   ├── ProbeProperties.java             probe.*（超时 + limits 嵌套）
│   │   ├── RateLimitProperties.java         probe.ratelimit.*
│   │   ├── ClockConfig.java                 提供 Clock bean（限流器注入，测试可换假时钟）
│   │   └── OpenApiConfig.java               OpenAPI 元信息（/v3/api-docs、/doc.html）
│   ├── controller/                          HTTP 边界：取参、调服务、转 DTO
│   │   ├── ProbeController.java             POST /api/v1/probe（单次）、POST /api/v1/probes（批量）
│   │   └── ApiExceptionHandler.java         @RestControllerAdvice：400 / 503
│   ├── dto/                                 HTTP 契约：请求/响应载荷（纯数据 + 映射）
│   │   ├── ProbeRequest.java                host / port / timeoutMs
│   │   ├── ProbeResponse.java               6 字段扁平响应
│   │   ├── BatchProbeRequest.java           targets / timeoutMs / concurrency
│   │   └── BatchProbeResponse.java          connected / skipped / durationMs / results
│   ├── domain/                              领域模型：值对象与枚举（零框架依赖）
│   │   ├── ProbeTarget.java                 host + port，构造即校验
│   │   ├── ProbeStatus.java                 7 种结果状态
│   │   └── ProbeResult.java                 单次结果 + 工厂方法
│   ├── service/                             服务层：接口 + 规则 + 异常
│   │   ├── ProbeService.java                单目标编排接口
│   │   ├── ProbeBatchService.java           批量编排接口
│   │   ├── TcpProbe.java                    单目标探测能力接口
│   │   ├── ProbeTimeouts.java               超时规则（缺省 / 截断 / 拒绝）
│   │   ├── ServerBusyException.java         闸门拒绝（→ 503）
│   │   └── impl/                            所有实现（类名一律 接口名+Impl，@Service）
│   │       ├── ProbeServiceImpl.java        并发闸门（Semaphore）+ 503
│   │       ├── ProbeBatchServiceImpl.java   批量：虚拟线程 + 批内并发 + 请求预算
│   │       └── TcpProbeImpl.java           JDK Socket 探测实现（内含 SocketFactory 接缝）
│   └── ratelimit/                           限流：L1（IP + 全局 QPS）
│       ├── RateLimitFilter.java             429 + Retry-After + X-RateLimit-*
│       ├── IpRateLimiter.java               每 IP 一个桶（ConcurrentHashMap）
│       ├── GlobalRateLimiter.java           全局单桶
│       ├── TokenBucket.java                 令牌桶算法（单桶锁、惰性补充）
│       └── Decision.java                    判定结果
└── src/test/java/com/yueyou/probe/
    ├── controller/                           Web 契约 + 真实 HTTP 端到端
    │   ├── ProbeControllerContractTest.java  单次：JSON 契约、超时、503（stub）
    │   ├── ProbeControllerBatchContractTest.java 批量：保序、汇总、400（stub）
    │   └── ProbeHttpEndToEndTest.java        真 Tomcat + 真 HttpClient（e2e）
    ├── service/
    │   ├── ProbeServiceTest.java             闸门：满了立即拒、异常也归还（stub）
    │   ├── ProbeBatchServiceTest.java        保序、批内并发、预算耗尽（stub）
    │   └── impl/                             探测引擎用例
    │       ├── TcpProbeImplRealTest.java   真实 socket（real）
    │       ├── TcpProbeImplOnlineTest.java 公网域名（real + online）
    │       └── TcpProbeImplStubTest.java   异常 → 状态映射（stub）
    ├── ratelimit/                            令牌桶 / 过滤器 / 配置绑定（stub）
    └── support/
        ├── TestProperties.java               测试用配置构造器
        ├── MutableClock.java                 可推进的测试时钟
        └── ConsoleTestReporter.java          逐条打印测试结果（SPI 注册）
```

测试资源：`src/test/resources/META-INF/services/org.junit.platform.launcher.TestExecutionListener`（注册上面的报告器）。

---

## 3. 包的职责边界

| 包 | 放什么 | 不放什么 | 允许依赖 |
| --- | --- | --- | --- |
| `controller` | 取参、构造领域对象、调 service、转 DTO、异常映射 | 业务规则、直接建 socket | `service`、`domain`、`dto` |
| `dto` | 请求/响应载荷、`from(ProbeResult)` 这类纯映射 | 业务逻辑、领域校验、Spring 注解 | `domain`（只读引用） |
| `domain` | 值对象、枚举、不变量 | 框架注解、JSON 注解、上层包 | 仅 JDK |
| `service` | **接口 + 规则 + 异常**：`ProbeService`、`ProbeBatchService`、`TcpProbe`、`ProbeTimeouts` | HTTP 概念、socket 细节 | `domain`、`config` |
| `service.impl` | **所有实现**：并发闸门、批量调度、JDK Socket 探测 | 被 Controller 直接依赖 | `domain`、`config`、`service` |
| `config` | `@ConfigurationProperties` 与 `@Configuration` | 业务逻辑 | 无（只被装配） |
| `ratelimit` | 令牌桶、Filter、限流入口 | 业务逻辑 | `config`（读限流参数）、Spring Web |

### 依赖方向（硬规则）

```
controller ──▶ service（接口）──▶ service.impl（实现）──▶ domain
     │                                   │
     ▼                                   ▼
   dto                             TcpProbeImpl → JDK Socket

service / ratelimit ──▶ config（读 ProbeProperties / RateLimitProperties）
config              ──▶ 无（只被别的层读取）
```

三条不可违反的规则：

1. **`domain` 不 import 任何上层包**——可以用 `grep -r "import com.yueyou.probe.controller" src/main/java/com/yueyou/probe/domain` 验证，必须为空；
2. **`dto` 不出现业务判断**——只允许字段、构造器、`from(...)` 映射；
3. **`controller` 只依赖 `service` 接口**——注入的是 `ProbeService` / `ProbeBatchService`，看不到 `service.impl` 里的信号量与虚拟线程；`service` 也不认识 HTTP（不返回 `ResponseEntity`，`ServerBusyException` 由 controller 翻译成 503）。

---

## 4. 一次请求经过哪些类

### 4.1 单次探测 `POST /api/v1/probe`

```
Tomcat
 └─ RateLimitFilter                ① IP 桶 → ② 全局桶；超限直接 429，不进 MVC
     └─ ProbeController            @RequestBody → ProbeRequest
         ├─ ProbeRequest.toTarget()        → ProbeTarget（校验）
         ├─ ProbeTimeouts.resolve(...)     → Duration（默认/截断）
         └─ ProbeService.probe(...)        ③ Semaphore.tryAcquire()
             └─ TcpProbeImpl.probe(...)  ④ DNS 解析 → Socket.connect(timeout)
                 └─ ProbeResult            （异常 → ProbeStatus）
     └─ ProbeResponse.from(result)         → JSON
```

失败路径：

| 位置 | 抛出 | 谁处理 | 结果 |
| --- | --- | --- | --- |
| `RateLimitFilter` | — | 自己写响应 | `429` + `Retry-After` |
| `ProbeRequest.toTarget()` | `IllegalArgumentException` | `ApiExceptionHandler` | `400` |
| Jackson 反序列化 | `HttpMessageNotReadableException` | 同上 | `400` |
| `ProbeService` | `ServerBusyException` | 同上 | `503` + `Retry-After: 1` |
| 引擎内部 | 无（吞成状态） | — | `200` + `status` |

### 4.2 批量探测 `POST /api/v1/probes`

```
RateLimitFilter → ProbeController.probeBatch(...)
    ├─ toTargets(request)              → List<ProbeTarget>（逐个校验）
    └─ ProbeBatchService.probeAll(...)
         ├─ Semaphore(concurrency)     批内并发
         ├─ 虚拟线程 × N               每个目标一个虚拟线程
         │    └─ ProbeService.probe    ④ 与单次共用同一个全局闸门
         └─ deadline（默认 10s）超时    → SKIPPED
    └─ BatchProbeResponse.of(...)      connected / skipped / durationMs / results（保序）
```

关键点：批量**没有**自己的闸门，它复用 `ProbeService` 的全局许可；批内 `concurrency` 只是防止一个请求把全局许可全占掉。

---

## 5. 关键类一览

| 类 | 行数 | 一句话 |
| --- | --- | --- |
| `RateLimitFilter` | 119 | 先 IP 后全局的两层限流，429 + `X-RateLimit-Scope` |
| `IpRateLimiter` | 68 | `ConcurrentHashMap<IP, TokenBucket>` + 容量上限 + 空闲回收 |
| `GlobalRateLimiter` | 29 | 单桶，挡"多 IP 分布式刷" |
| `TokenBucket` | 52 | 补充/扣减/取整，`Retry-After` 唯一来源 |
| `ProbeController` | 87 | 两个 POST 入口（单次 + 批量），只做取参、转领域对象、转 DTO |
| `ApiExceptionHandler` | 55 | 400（非法输入）+ 503（服务繁忙） |
| `ProbeService` / `ProbeServiceImpl` | 37 / 97 | 接口 + 实现：`Semaphore(64, fair)` 闸门 + 有上界的排队，`finally` 归还许可 |
| `ProbeBatchService` / `ProbeBatchServiceImpl` | 31 / 122 | 接口 + 实现：虚拟线程 + 批内并发 + 总预算 + 结果保序 |
| `ProbeTimeouts` | 41 | `@Component`；超时规则（缺省/截断/拒绝），单次与批量共用 |
| `TcpProbeImpl` | 133 | 探测引擎：DNS 分离、多 IP 回退、`nanoTime` 计时；内含 `SocketFactory` 接缝 |
| `ProbeTarget` | 48 | 归一化 + 校验（host/port 的唯一规则来源） |
| `ProbeResult` | 32 | 结果 + 工厂方法（禁止 `failed(CONNECTED)`） |

---

## 6. 装配关系

全部业务 bean 自动注册，**没有装配类**（`ProbeServiceConfig`、`RateLimitConfig` 都已删除）：

```
TcpProbeServiceApplication
   └─ @ConfigurationPropertiesScan
        ├─ ProbeProperties           probe.*（default-timeout-ms / max-timeout-ms / limits.*）
        └─ RateLimitProperties       probe.ratelimit.*

业务 bean（组件扫描自动注册）
   ├─ TcpProbeImpl   @Service  implements TcpProbe
   ├─ ProbeService     @Service  许可数 = probe.limits.max-inflight（64）
   ├─ ProbeBatchService @Service 上限 20 / 并发 8 / 预算 10s
   ├─ ProbeTimeouts    @Component 默认 2000 / 上限 10000
   ├─ IpRateLimiter    @Component IP 桶 qps 10 / burst 20
   ├─ GlobalRateLimiter @Component 全局桶 qps 200 / burst 400
   └─ RateLimitFilter  @Component Order = HIGHEST_PRECEDENCE + 10
```

另外 `config/ClockConfig` 提供一个 `Clock` bean（系统时钟）：限流器通过构造器注入它，测试时换成可推进的假时钟。

两类注解放进配置的写法对比：

| 写法 | 用在哪 | 为什么 |
| --- | --- | --- |
| `@Service` / `@Component` + 构造器注入 | 全部业务 bean（`ProbeService`、`ProbeBatchService`、`ProbeTimeouts`、两个限流器） | 依赖都是别的 bean，交给容器扫描最省事 |
| `@Configuration` | 只剩 `OpenApiConfig` | 它不是装配业务对象，只提供 OpenAPI 元信息 |

### 6.1 构造器：能交给 Lombok 的都交了

| 类 | 构造器来源 | 为什么 |
| --- | --- | --- |
| `ProbeController` | `@RequiredArgsConstructor` | 三个依赖都是 bean，纯赋值 |
| `RateLimitFilter` | `@RequiredArgsConstructor` | 同上，另加 `@Slf4j` |
| `ProbeBatchServiceImpl` | `@RequiredArgsConstructor` | 注入 `ProbeService` + `ProbeProperties`，按需读取 |
| `ProbeTimeouts` | `@RequiredArgsConstructor` | 注入 `ProbeProperties`，`resolve` 时取值 |
| `ProbeServiceImpl` | **手写** | 构造时要用许可数 `new Semaphore(n, true)`；Lombok 只生成赋值语句，无法派生对象 |
| `IpRateLimiter` | `@RequiredArgsConstructor` | 注入 `RateLimitProperties` + `Clock`，桶在首次请求时按配置创建 |
| `GlobalRateLimiter` | **手写** | 构造时要 `new TokenBucket(globalBurst, globalQps)`，属于派生对象 |

配置的合法性（`max-inflight > 0`、`max-timeout-ms ≥ default` 等）统一放在 properties record 的**紧凑构造器**里，
服务类不再重复校验——配置写错在启动阶段就失败，而不是等第一个请求。

测试侧用 `support/TestProperties` 造配置对象，避免每处都写一长串参数：

```java
new ProbeServiceImpl(probe, TestProperties.probe(64));
new ProbeBatchServiceImpl(probeService, TestProperties.probe(64, 20, 8, Duration.ofSeconds(5)));
```

### 6.1.1 为什么 `ProbeServiceImpl` 的构造器不用写 `@Autowired`，`TcpProbeImpl` 却要

这是 Spring 的**"单一构造器"规则**（Spring 4.3 起）：

> 一个 bean 类如果**只有一个构造器**（且带参数），容器就直接用它做构造器注入，不需要任何注解。

`ProbeServiceImpl` 只有一个构造器，所以哪怕什么都没标也会被注入：

```java
public ProbeServiceImpl(TcpProbe probe, ProbeProperties properties) { ... }   // 自动注入
```

`TcpProbeImpl` 有两个构造器，容器无法判断用哪个，于是退回到"找无参构造器"，找不到就报错：

```
Failed to instantiate [TcpProbeImpl]: No default constructor found
```

所以必须显式指认一个：

```java
@Autowired                                   // 两个构造器时必须标
public TcpProbeImpl(ProbeProperties properties) { this(properties, Socket::new); }

TcpProbeImpl(ProbeProperties properties, SocketFactory socketFactory) { ... }  // 测试用
```

字节码核对（`javap -p`）：

| 类 | 构造器数量 | 结果 |
| --- | --- | --- |
| `ProbeServiceImpl` | 1 | 自动注入 |
| `ProbeBatchServiceImpl`（Lombok 生成） | 1 | 自动注入 |
| `ProbeController`（Lombok 生成） | 1 | 自动注入 |
| `TcpProbeImpl` | 2 | 必须 `@Autowired` |

这也解释了为什么 `@RequiredArgsConstructor` 能代替 `@Autowired`：它在**编译期只生成一个**构造器，
运行时容器看到的仍然是"单构造器"，规则自动生效——注解不是注入的条件，"唯一"才是。

---

### 6.2 配置项如何生效

```
application.yaml  →  @ConfigurationProperties(record + @DefaultValue)  →  @ConfigurationPropertiesScan 注册
                                                                          ↓
                                                              构造器注入到 @Service / @Component
```

`@ConfigurationPropertiesScan` 放在启动类上，扫描 `com.yueyou.probe` 下所有 `@ConfigurationProperties`，
因此新增一个配置类只需两步：写 record + 在 yaml 加同名键，不再需要 `@EnableConfigurationProperties`。

---


## 7. 配置项（按 yaml 结构）

```yaml
server.port: 8080
probe:
  default-timeout-ms: 2000     # timeoutMs 缺省
  max-timeout-ms: 10000        # timeoutMs 上限（截断）
  limits:
    max-inflight: 64           # 全局在途探测数 → 503
    max-wait-millis: 200       # 并发满时排队上限（0=不排队）
    max-targets-per-request: 20
    default-concurrency: 8
    request-deadline: 10s      # 批量总预算 → SKIPPED
  engine:                      # 引擎安全边界（业务层已先截断）
    min-timeout-ms: 1          # 0/负数 → 按 1ms，避免"永不超时"
    max-timeout-ms: 60000      # 极端入参的上限
  ratelimit:
    enabled: true
    qps-per-ip: 10 / burst-per-ip: 20
    global-qps: 200 / global-burst: 400
    trust-forwarded-for: false
    max-tracked-ips: 10000 / idle-ttl: 10m
    clean-interval-requests: 1000   # 每 N 次请求顺带清理空闲桶
```

**代码里不留可调数值**：超时边界、清理间隔、并发度、预算这类"可以也应该被调"的数字全部来自配置；
只有协议常量（端口 1–65535、主机名长度 253）留在 `ProbeTarget` 里——那是 DNS/TCP 规范，不是运维参数。

字段含义与调优公式见 [data-model.md](data-model.md) 第 8 节与 [rate-limit.md](rate-limit.md) 第 5 节；
**时间类参数（超时 / 排队 / 批量预算 / 退避）的完整说明与最坏耗时推导见 [timeout.md](timeout.md)**。

---

## 8. 测试布局

| Tag | 测试类 | 数量 | 依赖 |
| --- | --- | --- | --- |
| `real` | `TcpProbeImplRealTest` | 7 | 本机 socket |
| `real`+`online` | `TcpProbeImplOnlineTest` | 1 | 公网 DNS（不可用则 SKIP） |
| `stub` | `TcpProbeImplStubTest`、`ProbeServiceTest`、`ProbeBatchServiceTest`、`ProbeControllerContractTest`、`ProbeControllerBatchContractTest`、`IpRateLimiterTest`、`GlobalRateLimiterTest`、`RateLimitFilterTest`、`RateLimitPropertiesTest`、`ProbePropertiesTest` | 57 | 无网络 |
| `e2e` | `ProbeHttpEndToEndTest` | 11 | 真 Tomcat（随机端口） |

两条支撑：

- `support/MutableClock`：限流/超时类用例推进时间，不用 `Thread.sleep`；
- `support/ConsoleTestReporter`：JUnit Platform 的 `TestExecutionListener`，用 `META-INF/services` 自动注册，逐条打印 `[TEST] PASS/FAIL` 与分类汇总。

```powershell
mvn test                      # 76 个
mvn test -Dgroups=stub        # 只跑虚拟测试
mvn test -Dgroups=e2e         # 只跑真实 HTTP
mvn test -DexcludedGroups=online
```

---

## 9. 改动指引（改 X 要动哪些文件）

| 目标 | 需要改动 |
| --- | --- |
| 加一个探测接口 | `dto/` 加请求响应 → `controller/` 加方法（带 `@Operation`）→ （复用）`service/ProbeService` |
| 加一种结果状态 | `domain/ProbeStatus` → `TcpProbeImpl` 的异常映射 → `data-model.md` 状态表 → 至少 1 个 stub 用例 |
| 调整限流参数 | 只改 `application.yaml`（`probe.ratelimit.*`），代码不动 |
| 加一层限流（如目标级冷却） | 新建 `ratelimit/TargetCooldown` → `RateLimitFilter` 或 `ProbeBatchService` 中调用 → 配置项 + 用例 |
| 调整并发/预算 | `application.yaml` 的 `probe.limits.*`；规则本身在 `ProbeBatchService` |
| 改响应字段 | `dto/` → 受影响的测试断言 → `data-model.md` 字段表与变更记录（注意兼容性） |
| 换探测实现（如 NIO） | 在 `service/impl` 实现 `service/TcpProbe`，其余层不动 |

---

## 10. 文档地图

| 文档 | 回答什么问题 | 什么时候看 |
| --- | --- | --- |
| `README.md`（待写） | 怎么跑起来、怎么验证 | 第一次接触项目 |
| 本文 `structure.md` | 代码怎么组织、改哪里 | 动手改代码前 |
| `implementation.md` | 做成了什么、为什么这么设计（含取舍表） | 想知道"为什么不用 GET/线程池/连接池" |
| `data-model.md` | 字段、状态码、兼容性规则 | 对接接口 / 改 DTO |
| `rate-limit.md` | 限流算法、参数推导、两层如何配平 | 调限流 / 被问限流怎么做 |
| `timeout.md` | **所有时间参数**：超时、排队、批量预算、退避、时钟选择、最坏耗时 | 调超时 / 被问"最坏等多久" |
| `plan.md` | 三天排期、风险、待办 | 了解项目边界与后续计划 |
| `犀思云-试题.pdf` | 原始题目 | 对需求来源 |

---

## 11. 构建产物

```
target/
├── classes/                          编译后的 class（含 application.yaml）
├── test-classes/                     测试 class + META-INF/services
├── surefire-reports/                 JUnit 原始报告（IDE/CI 解析用）
└── tcp-probe-service-0.0.1-SNAPSHOT.jar   约 21 MB，java -jar 可直接启动
```

```powershell
mvn clean package -DskipTests
java -jar target/tcp-probe-service-0.0.1-SNAPSHOT.jar --server.port=8080
```
