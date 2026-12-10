# 限流组件设计

## 1. 背景与目标

幂等解决「同一个请求重复打进来」，限流解决「不同请求一起打进来」。两者都要在业务代码之前拦，但语义完全不同：幂等是去重，限流是按容量放行。

目标是给服务内接口提供一层开销极小的限流，并且限流本身不能成为故障源：

- 一个注解声明 QPS 与突发容量，超出直接 429，不排队、不阻塞线程。
- 判定用 Redis 令牌桶 Lua 脚本，一次往返完成「取时间 → 补令牌 → 扣减 → 写回」，多实例共享同一份额度。
- 支持按业务维度限流（用户 ID、租户、接口参数），而不只是全局限一个数。
- Redis 不可用时默认放行（fail-open）：限流是保护手段，不该在它自己挂掉时把整站打死。

**非目标**：

- 不做排队与削峰（需要队列，属于消息组件）。
- 不做网关层的全局限流。网关 `RequestRateLimiter` 需要给网关引入 Redis 依赖、会改变现有路由与集成测试的启动条件，单独作为下一轮处理，见第 9 节。
- 不做动态规则推送（Nacos 规则中心），当前只支持注解与代码调用两种入口。

## 2. 模块与依赖

新增 `components/athena-component-ratelimit`，坐标 `org.athena:athena-component-ratelimit`，版本由 `athena-bom` 管理。

```
com.spring.cloud.common.ratelimit
├── annotation/RateLimit.java           @RateLimit 注解
├── aspect/RateLimitAspect.java         拦截并把拒绝转成 429
├── service/RateLimiter.java            编程式入口：tryAcquire(scope, key, permits, burst)
├── store/RateLimitStore.java           存储 SPI
├── store/RedisRateLimitStore.java      Lua 令牌桶实现
├── support/RateLimitKeyResolver.java   SpEL 解析 + 摘要
├── exception/RateLimitException.java   429 异常
└── config/                            属性 + 自动装配
```

依赖：`athena-common-core`、`spring-boot-starter-aspectj`、`spring-boot-starter-data-redis`。Lua 脚本放在组件 `resources/lua/token_bucket.lua`，通过 `DefaultRedisScript` 的 `EVALSHA` 执行，脚本只传一次。

**与幂等组件的重复代码**：两个组件各有一份 30 行的 SpEL 解析器。抽到 `common-core` 可以让两边共用，但那要给公共层引入 `spring-expression` 依赖，而 `components` 之间又禁止互相依赖。在两个组件各自持有一份小工具的成本更低，也更符合当前分层约定。

## 3. 注解与配置

```java
@RateLimit(permits = 20, burst = 40, key = "#userId")
```

| 属性 | 默认值 | 说明 |
| --- | --- | --- |
| `permits` | `-1` | 每秒补充的令牌数，即稳态 QPS；`-1` 取配置默认值 |
| `burst` | `-1` | 桶容量，允许的瞬时突发；`-1` 等于 `permits` |
| `key` | `""` | SpEL 限流维度；为空时按「接口」限流，即该接口全局共享额度 |
| `message` | `""` | 自定义拒绝文案 |

配置项（`athena.ratelimit.*`，默认值写在 `AthenaRateLimitProperties`）：

| 配置 | 默认值 | 说明 |
| --- | --- | --- |
| `enabled` | `true` | 关闭后不装配切面 |
| `key-prefix` | `athena:rate` | Redis 键前缀 |
| `default-permits` | `10` | 默认每秒令牌数 |
| `default-burst` | `0` | `0` 表示等于 `permits` |
| `fail-open` | `true` | Redis 不可用时放行；限流是保护措施，默认不让它拖垮业务 |

**为什么限流默认 fail-open，幂等默认 fail-closed**：幂等失效会产生重复扣款这类不可逆结果；限流失效只是少了一层保护，业务本身还能扛。两者的默认值必须按「失效后的最坏结果」来定，不能图省事统一。

## 4. 令牌桶算法与 KEY

Lua 脚本（`token_bucket.lua`）一次调用完成全部状态变更：

```
读取 {tokens, ts} → 按 (now - ts) 补令牌（上限 burst）
→ 令牌够则扣减并返回 1，不够返回 0 → 写回 tokens/ts → 刷新 TTL
```

- 桶用 `Hash` 存两个字段，比两个独立 key 少一次往返，也不会出现「令牌和时间为写入成功但另一半失败」的中间态。
- TTL 取 `ceil(burst / permits) + 60` 秒：桶空后重新装满所需时间再加一分钟余量，冷 key 不会常驻 Redis。
- KEY 结构：`athena:rate:{scope}:{digest}`。`scope` 是 `类名#方法名`（注解方式）或调用方传入的任意作用域（编程式），`digest` 是 SpEL 结果或空串的 SHA-256 前 32 位。把接口签名放进 key，避免两个接口共用同一个额度，也避免用户 ID 明文进 Redis。
- 时间取应用侧 `System.currentTimeMillis()` 并作为参数传入脚本，不用 Redis `TIME`：多实例时钟偏差在秒级以内时对令牌桶影响可忽略，而 `TIME` 会让脚本不能标记为只读复制。

## 5. 执行时序

```
请求 → RateLimitAspect 解析 key → RateLimiter.tryAcquire
       ├─ Lua 返回 1 → 执行业务
       └─ Lua 返回 0 → 抛 RateLimitException(429)
Redis 异常 → fail-open：打 WARN 放行；fail-closed：抛 503
```

切面顺序 `Ordered.HIGHEST_PRECEDENCE + 50`，比幂等切面（`+100`）更外层：先判断「这一秒还有没有额度」，再判断「这个请求是不是重复的」。限流的判定成本更低，也更能保护后面的 Redis 交互。

`RateLimiter` 同时对外开放编程式接口，消息消费、定时任务、第三方回调这类没有注解的场景直接调用：

```java
if (!rateLimiter.tryAcquire("sms:send", phone, 5, 10)) {
    // 本轮不发送
}
```

## 6. 失败与边界

| 场景 | 行为 |
| --- | --- |
| 桶内令牌充足 | 放行并扣减 |
| 令牌不足 | 429，`code=429`，不排队 |
| 瞬时突发 | 允许最多 `burst` 个，之后按 `permits/秒` 匀速补充 |
| 多实例 | 共用同一个 Redis 桶，额度不叠加 |
| 不同 key | 各自独立计数 |
| Redis 不可用 | 默认放行；`fail-open=false` 时 503 |
| 表达式解析失败 | 首次调用即抛异常，属于接入错误，不静默降级 |
| 非 public / 同类内部调用 | AOP 不生效，与 `@Transactional` 的限制一致 |

## 7. 接入方式

```xml
<dependency>
    <groupId>org.athena</groupId>
    <artifactId>athena-component-ratelimit</artifactId>
</dependency>
```

```java
@PostMapping("/sms")
@RateLimit(permits = 1, burst = 3, key = "#phone")
public Result send(@RequestParam String phone) { ... }
```

429 响应沿用现有协议：`{"code":"429","message":"请求过于频繁，请稍后再试"}`，由 `ResponseControllerAdvice` 输出，前端不需要新协议。

## 8. 测试与验收

| 层次 | 类 | 覆盖点 | 依赖 |
| --- | --- | --- | --- |
| 单元 | `RateLimitAspectTest` | 阈值内放行、超限 429、key 维度隔离、默认值回退、fail-open / fail-closed、自定义文案 | 内存 Store |
| 单元 | `RateLimitAutoConfigurationTest` | 默认装配、`enabled=false`、自定义 Store 覆盖 | `ApplicationContextRunner` |
| 集成 | `RedisRateLimitStoreTest` | 容量内放行、按时间补充令牌、多 key 隔离、大并发不超发、TTL 存在 | Testcontainers `redis:7.4-alpine` |
| 集成 | `RateLimitIntegrationTest` | 真实 HTTP：3 次 200 第 4 次 429；不同 key 独立；等待补充后重新放行 | Testcontainers Redis + 随机端口 |

验收标准：

1. 四个测试类全绿，单元测试覆盖上表全部场景。
2. 全量 `mvn -B -Pexamples,extensions clean install` 通过，Checkstyle / Spotless 无告警。
3. 并发场景断言「成功次数恰好等于桶容量」，不是「小于等于」——超发是限流组件最严重的问题。
4. 拒绝响应为 `429` + `{"code":"429",...}`，与幂等组件的 409 保持同一套错误协议。

## 9. 后续衔接

- 网关层 `RequestRateLimiter`（按用户或 IP 的入口限流）下一轮做：需要 `spring-boot-starter-data-redis-reactive`、`KeyResolver`，并要同步调整 `GatewayRoutingIntegrationTest` 的启动条件，不能顺手塞进本轮。
- 熔断降级组件与本组件独立：限流拦「进来的流量」，熔断管「出去的下游依赖」。
- 后续如果要做规则热更新，`RateLimiter.tryAcquire` 的参数可以从配置中心读，切面不用改。