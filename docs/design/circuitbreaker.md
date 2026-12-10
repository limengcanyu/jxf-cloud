# 熔断降级设计

## 1. 背景与目标

前面的幂等与限流解决的是「进来的请求」，熔断降级解决的是「出去的下游依赖」。order 调 stock 扣库存，stock 卡住或报错时，如果 order 一直等，线程池会被拖满，故障从下游扩散到上游，最后整条链一起挂。

目标是给服务间调用加一层保护，并且不把技术选型强加给业务：

- 下游连续失败或响应过慢时，快速失败，不再发真实请求（熔断打开）。
- 熔断期间直接返回统一的 `Result` 降级响应，业务代码不写 try/catch。
- 同一个工程里允许两种实现并存，但**由服务自己选一个**，不是运行时切换。

**非目标**：

- 不做网关层的熔断。网关只管路由与鉴权，下游保护由调用方负责，责任更清楚。
- 不做重试编排。重试会放大下游压力，需要和幂等一起设计，单独一轮。
- 不做 Sentinel 控制台的部署（那是运维侧的事），只提供静态规则注册这条无外部依赖的路径。

## 2. 双实现策略

| | resilience4j | Sentinel |
| --- | --- | --- |
| 模块 | `components/athena-component-circuitbreaker` | `extensions/athena-component-circuitbreaker-sentinel` |
| 包名 | `com.spring.cloud.common.circuitbreaker` | `com.spring.cloud.common.sentinel` |
| 规则来源 | `application.yml`（`athena.circuitbreaker.*`） | 静态配置注册 + 可选 Nacos/Dashboard |
| 观测 | `/actuator/circuitbreakers`、Micrometer | Dashboard / 日志 |
| 外部依赖 | 无 | Dashboard 或 Nacos |
| 默认选择 | 是 | 否，按需 |

三条硬约束：

1. **同一服务的 classpath 上只能有一个实现**，两个都在就启动失败，见第 7 节。
2. **对外契约同形**：都返回 `Result`，熔断统一 `503`，超时统一 `504`，与已有的 `409`（幂等）、`429`（限流）构成一套错误协议。
3. **包名不同**：两个模块不放同一个 package，避免同时出现时的类冲突。

不放在 `components/` 的原因：`components/` 的定义是「当前有服务依赖的组件」，现在没有任何服务用 Sentinel，放进去等于给所有服务加一个没人用的默认依赖。等真有服务要用，一行 `<module>` 移过去即可。

## 3. 统一降级协议

`FallbackResults.of(Throwable)` 把各种底层异常归一到 `Result`：

| 底层异常 | HTTP | code | message |
| --- | --- | --- | --- |
| `CallNotPermittedException`（resilience4j 熔断打开） | 503 | `503` | 下游服务已熔断，请稍后重试 |
| `TimeoutException` / `SocketTimeoutException` | 504 | `504` | 下游服务响应超时，请稍后重试 |
| 其它（连接失败、5xx、业务异常透传） | 503 | `503` | 下游服务暂不可用，请稍后重试 |

Sentinel 侧多一条：`BlockException` 且规则为降级 → 503；限流类 block 在服务内已由 `@RateLimit` 负责，这里只做保底映射。

## 4. resilience4j 组件

```
com.spring.cloud.common.circuitbreaker
├── config/AthenaCircuitBreakerProperties.java
├── config/CircuitBreakerAutoConfiguration.java     默认策略 + Customizer + 互斥守卫
├── support/ResultFallbackFactory.java              Feign FallbackFactory 基类
├── support/FallbackResults.java                    异常 → Result 映射
└── support/CircuitBreakerConflictGuard.java        互斥检测
```

默认策略（可被 `athena.circuitbreaker.*` 覆盖）：

| 参数 | 默认值 | 理由 |
| --- | --- | --- |
| `failure-rate-threshold` | 50% | 一半失败就打开，比 100% 更早止损 |
| `slow-call-duration` | 2s | 慢调用按超时的一半计 |
| `slow-call-rate-threshold` | 80% | 慢调用占八成也打开 |
| `sliding-window-size` | 20 | 够平滑又不迟钝 |
| `minimum-number-of-calls` | 10 | 样本太少不统计，避免启动期误熔断 |
| `wait-duration-in-open-state` | 10s | 打开后 10 秒再试探 |
| `permitted-number-of-calls-in-half-open-state` | 3 | 少量试探，不全量放开 |
| `timeout` | 3s | TimeLimiter，超过即降级 |

通过 `Customizer<Resilience4JCircuitBreakerFactory>` 注入默认配置，不改 Spring Cloud 的自动装配，也不和业务自定义的 per-client 配置冲突。

业务侧写法：

```java
@FeignClient(name = "athena-stock-service", fallbackFactory = StockFallbackFactory.class)
public interface StockClient { ... }

@Component
class StockFallbackFactory extends ResultFallbackFactory<StockClient> {
    @Override
    protected StockClient fallback(Throwable cause) {
        return request -> degrade(cause);
    }
}
```

`degrade(cause)` 调的是基类提供的 `FallbackResults.of(cause)`，业务只决定返回什么形状。

## 5. Sentinel 组件

```
com.spring.cloud.common.sentinel
├── config/SentinelCircuitBreakerProperties.java     静态规则 + 开关
├── config/SentinelAutoConfiguration.java            规则注册 + 互斥守卫
├── support/SentinelResultFallbackFactory.java       同形 fallback 基类
├── support/SentinelFallbackResults.java             异常 → Result 映射
└── support/CircuitBreakerConflictGuard.java
```

规则用 `athena.circuitbreaker.sentinel.rules` 静态声明，启动时 `DegradeRuleManager.loadRules` 注册，不需要 Dashboard 也能跑；要接 Nacos 或控制台时保留现有 `NacosRuleConfig`（会重写为按需开启）。

规则字段：`resource`、`grade`（0 慢调用比例 / 1 异常比例 / 2 异常数）、`count`、`time-window`、`min-request-amount`、`slow-ratio-threshold`、`stat-interval-ms`。

## 6. 模块改动

- 新增 `components/athena-component-circuitbreaker`（resilience4j 实现）。
- `extensions/athena-component-circuitbreaker-sentinel` 由 demo 改造为真组件：删除 `SentinelController`、`SentinelService`、`SentinelConfig`、`ControllerAdvice`，保留并重写规则配置。
- 删除 `extensions/athena-component-circuitbreaker-resilience4j`（demo，已被新组件取代），同步清理 `extensions/pom.xml`、BOM、README。
- `athena-bom` 纳入新组件版本。

## 7. 互斥守卫

两个组件各带一个守卫，启动时检查「对方的标志类是否在 classpath」，同时存在就抛异常：

```
IllegalStateException: 同一服务只能引入一个熔断实现，检测到 resilience4j 与 Sentinel 同时存在，
请移除 athena-component-circuitbreaker 或 athena-component-circuitbreaker-sentinel 其中之一
```

用启动期失败替代「偶发地由某一个生效」，是因为后者表现为随机降级、随机错误码，线上极难定位。

## 8. 测试与验收

| 组件 | 测试类 | 覆盖点 |
| --- | --- | --- |
| resilience4j | `FallbackResultsTest` | 熔断 → 503、超时 → 504、普通异常 → 503、原始异常信息不泄露 |
| resilience4j | `CircuitBreakerAutoConfigurationTest` | 默认装配、`enabled=false`、阈值从配置生效、Customizer 生效 |
| resilience4j | `CircuitBreakerConflictGuardTest` | 引入 Sentinel 时启动失败且提示可读 |
| resilience4j | `CircuitBreakerIntegrationTest` | 真实 HTTP：桩服务正常 → 200；桩服务关闭 → 连续失败后降级 503；熔断期间不再打桩服务 |
| sentinel | `SentinelAutoConfigurationTest` | 静态规则注册成功、`enabled=false` 不注册 |
| sentinel | `SentinelFallbackResultsTest` | `BlockException` → 503、其它异常 → 503/504 |
| sentinel | `CircuitBreakerConflictGuardTest` | 引入 resilience4j 时启动失败 |

验收标准：

1. 两个组件的测试全绿，resilience4j 的集成测试跑真实 Feign + 真实 HTTP 桩，不用 mock 顶替「熔断打开」这个行为。
2. 全量 `mvn -B -Pexamples,extensions clean install` 通过，Checkstyle / Spotless 无告警。
3. 降级响应为 `503/504` + 统一 `Result`，`code` 与 HTTP 状态码一致。
4. 两个组件同时引入时，应用启动即失败，错误信息能直接告诉使用者该删哪个依赖。

## 9. 后续衔接

- 网关层限流已在本轮之后落地：不用 Gateway 自带 `RequestRateLimiter`，改为自研响应式全局过滤器（见 `docs/design/ratelimit.md` 第 10 节），与熔断互不影响。
- 可靠消息（outbox + 定时投递 + 消费幂等）已落地（见 `docs/design/reliable-message.md`）。
- 熔断打开时只做「快速失败 + 统一文案」，没有本地缓存兜底；后续如需读侧兜底，在 `ResultFallbackFactory` 之外单独提供降级数据源，不写进工厂里。

## 10. 熔断接真实调用链（已实现）

上一轮只验证了组件自身在桩服务上的行为；本轮把它接到 order → stock / point 的真实业务调用上。

**改造点**

| 位置 | 改动 |
| --- | --- |
| `StockFeignClient` / `PointFeignClient` | 返回值 `Boolean` → `Result`；`@FeignClient` 显式挂 `fallbackFactory = StockFallbackFactory.class` / `PointFallbackFactory.class`，`url` 用 `${stock.service.url:}` 等等价占位，本地无注册中心也能跑 |
| `StockFallbackFactory` / `PointFallbackFactory` | `@Component` 继承 `ResultFallbackFactory<T>`，`fallback()` 直接返回 `degrade(cause)`，熔断 503 / 超时 504 文案统一由组件产出 |
| `StockController` / `PointController` | 接口返回 `Result`，与服务端统一响应体一致，Feign 解码不再依赖裸 `Boolean` |
| `OrderServiceImpl` | 新增 `requireSuccess(Result)`：`code` 非 `"0"` 或为 null 时抛 `ApiException(503, code, message)`，让降级与本地订单事务回滚在同一个事务边界内完成 |
| `OrderController` | 五个下单接口统一返回 `Result` |
| `application.yml` | `spring.cloud.openfeign.circuitbreaker.enabled: true` |

**`Result` 必须可反序列化**

`Result` 原先只有 `@Builder @Data`，Lombok 只生成全参构造，Jackson 反序列化时报
`DecodeException: Type definition error: [simple type, class com.spring.cloud.common.dto.Result]`，
Feign 侧表现为「下游返回 200 也走 fallback」。补 `@NoArgsConstructor` / `@AllArgsConstructor` 后修复，序列化格式不变，对既有接口契约无影响。

**契约影响**

stock / point 的 `/deduct`、`/increase` 返回体由 `true`/`false` 变为 `Result{code:"0",data:true}`。当前调用方只有 order-service，已同步改造；外部若直连这两个接口需按 `Result` 解析。

**验收用例**（`PlaceOrderDegradeIntegrationTest`）

- 真实 MySQL（Testcontainers `mysql:8.4` + `docs/sql/order.sql`）+ JDK `HttpServer` 冒充库存服务，`@SpringBootTest(RANDOM_PORT)` 走完整 HTTP → Controller → Service → Feign 链路。
- 用例一：库存正常，下单 200、`code="0"`、订单落库 1 条。
- 用例二：库存连续 500，前两次各打一次下游（`minimum-number-of-calls=2`）后熔断打开，第三次返回 503 + 「下游服务已熔断」，下游命中次数不再增长，订单条数回到调用前（事务回滚）。
- 两个用例之间调用 `CircuitBreakerRegistry` 重置熔断器，避免前一个用例的调用记录污染滑动窗口。