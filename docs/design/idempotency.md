# 幂等组件设计

## 1. 背景与目标

写接口（下单、扣库存、加积分、退款）最常见的线上事故是重复提交：用户连点、网络超时重试、网关重发、消息重复消费。这些请求带着相同的业务语义到达服务端，如果没有拦截，就会产生两笔订单、两次扣减。

目标是提供一个「加一个依赖 + 一行注解」就能用的幂等能力，并且默认行为安全：

- 同一业务语义的并发或重复请求，只允许一个通过，其余立即失败（快速失败，不排队、不阻塞线程）。
- 业务执行失败不占坑：抛异常就释放，允许用户修正后重试。
- 令牌模式下一枚令牌只能成功用一次。
- 校验失败返回统一的 `Result` 结构和 409 状态码，前端可直接识别。

**非目标**（明确不做，避免后续误期待）：

- 不做「重复请求直接返回第一次的结果」的响应缓存。缓存响应体要处理序列化、数据权限、响应头，复杂度远高于收益；需要时由业务自己做。
- 不做分布式锁式的排队等待。第二秒的重复请求没有等待价值，拒绝比排队更快把结果告诉用户。
- 不接管消息消费幂等。消息侧会复用本组件的 `IdempotentStore`，但消费语义（偏移量、重试次数）属于可靠消息组件。
- 不做接口级全局开关的灰度，只有组件级 `enabled`。

## 2. 模块与依赖

新增 `components/athena-component-idempotent`，坐标 `org.athena:athena-component-idempotent`，版本由 `athena-bom` 统一管理。

```
com.spring.cloud.common.idempotent
├── annotation/Idempotent.java            @Idempotent 注解
├── enums/IdempotentType.java             PARAM / TOKEN
├── aspect/IdempotentAspect.java          @Around 拦截，判定放行与拒绝
├── store/IdempotentStore.java            存储 SPI（唯一需要替换的接口）
├── store/RedisIdempotentStore.java       默认实现：StringRedisTemplate
├── support/IdempotentKeyResolver.java    SpEL 解析 + 摘要
├── service/IdempotentTokenService.java   令牌签发与作废
├── exception/IdempotentException.java    409 冲突异常
└── config/                               属性 + 自动装配
```

依赖只有四个：`athena-common-core`（`ApiException`/`Result`）、`spring-boot-starter-aop`、`spring-boot-starter-data-redis`、Lombok 不需要（属性类手写 getter/setter，减少编译期耦合）。

**为什么不把 `extensions/athena-component-redis` 提升到 `components/`**：幂等只需要一个 `StringRedisTemplate`，而那个组件带的是 `RedisTemplate<String,Object>`（Jackson 序列化）加一组 `Operations` Bean 和 `RedisService`。用一个键值判断去换取整套对象序列化配置不划算，也会让所有接幂等的服务被动依赖 Redisson 启动器。`extensions/` 里的 redis 组件保持原样，等真正有服务需要 `RedisService` 时再提升。

## 3. 注解与配置

```java
@Idempotent(type = IdempotentType.PARAM, key = "#request.userId + ':' + #request.skuId", ttlSeconds = 30)
```

| 属性 | 默认值 | 说明 |
| --- | --- | --- |
| `type` | `PARAM` | `PARAM` 按参数去重；`TOKEN` 按一次性令牌消费 |
| `key` | `""` | SpEL 表达式；为空时对全部入参做摘要 |
| `ttlSeconds` | `-1` | 去重窗口；`-1` 取配置里的 `default-ttl` |
| `message` | `""` | 自定义拒绝文案，为空取默认文案 |

配置项（`athena.idempotent.*`，默认值写在 `AthenaIdempotentProperties` 里，组件不额外附带 yml 片段——仓库里组件的 `application-*.yml` 没有任何服务 import，发布出去就是死配置）：

| 配置 | 默认值 | 说明 |
| --- | --- | --- |
| `enabled` | `true` | `false` 时不装配切面，注解变成无副作用的标记 |
| `key-prefix` | `athena:idem` | Redis key 前缀，多环境共用一个库时用来隔离 |
| `default-ttl` | `10s` | 默认去重窗口 |
| `token-ttl` | `10m` | 令牌签发后的有效期 |
| `fail-open` | `false` | Redis 不可用时是否放行；默认拒绝（宁可不服务，也不重复扣钱） |

SpEL 使用真实参数名（`#request`、`#orderId`），依赖编译期 `-parameters`，本轮在根 pom 统一打开；也可以用 `#p0`/`#a0` 按下标取参，不依赖参数名。

## 4. KEY 设计

统一结构：`{key-prefix}:{mode}:{...}`，全部走 `StringRedisTemplate`，值是固定标记 `1`，只看 key 存在性。

```
PARAM  athena:idem:p:com.x.OrderController#create:9f2c...   （SHA-256 前 32 位十六进制）
TOKEN  athena:idem:t:6a1f0e2d9c4b4f3a8e7d5c2b1a0f9e8d
```

- **PARAM**：`方法签名 + 摘要(SpEL 结果或全部入参)`。方法签名进 key 是为了让不同接口用同一个业务键互不干扰（同一个订单号，下单和取消是两件事）。摘要而不是明文，是因为 Long 型 ID、手机号、地址这类参数直接进 key 既长又不该在 Redis 里裸奔。
- **TOKEN**：令牌本身就是随机 UUID（32 位十六进制），不再摘要。`IdempotentTokenService.issue()` 生成并写入 `athena:idem:t:<token>`，消费即删除。

摘要算法 SHA-256（JDK 自带，不加依赖），取前 32 位十六进制，碰撞概率在业务量级下可忽略。

## 5. 执行时序

### 5.1 PARAM 模式

```
请求 → 切面解析 key → SETNX (key, "1", ttl)
                      ├─ true  → 执行业务方法 → 返回
                      └─ false → 抛 IdempotentException(409)
异常路径：业务方法抛异常 → DEL key → 异常继续抛出
```

`SETNX` 是单条 Redis 命令，天然原子：N 个并发请求只有一个拿到 `true`，其余全部 409，不需要额外加锁，也不存在「先 GET 再 SET」的竞态。

### 5.2 TOKEN 模式

```
签发：GET /idempotent/token → 写入 athena:idem:t:<uuid> (token-ttl) → 返回 uuid
提交：请求头带令牌 → 切面 DEL key
                     ├─ 删除成功（1）→ 执行业务
                     └─ 删除失败（0）→ 抛 IdempotentException(409)「令牌无效或已使用」
```

令牌用 `DEL` 的返回值判定，同样是一条命令完成「判断 + 消费」。业务失败**不返还**令牌，这是有意为之：令牌代表一次提交机会，用过即失效，用户要重试就重新取一枚，避免同一枚令牌被反复消耗造成无限重试。

### 5.3 切面顺序

`@Order(Ordered.HIGHEST_PRECEDENCE + 100)`，在事务切面之外。幂等判定必须在事务开启前完成，否则重复请求会先拿连接、占事务，再被拒绝，白白消耗连接池。释放动作发生在业务异常抛出后、事务回滚前，实际落库结果由事务保证，不会出现「key 释放了但数据提交了」。

## 6. 失败与边界

| 场景 | 行为 |
| --- | --- |
| 业务方法抛异常 | PARAM 释放 key（允许重试），TOKEN 令牌已作废 |
| 参数没变、TTL 内重复提交 | 409，`code=409`，`message` 为注解文案或默认文案 |
| TTL 到期 | key 自动过期，同一参数重新放行；这是「窗口内去重」，不是永久唯一约束 |
| 并发同一 key | 只有一个 `SETNX/DEL` 成功，其余 409 |
| Redis 连不上 | `fail-open=false`：抛 `503`「幂等校验不可用」；`fail-open=true`：打 WARN 放行 |
| 注解在非 public / 同类内部调用 | AOP 不生效，与 `@Transactional` 同样的限制，文档说明不做兼容 |
| `key` 表达式解析失败 | 启动后首次调用即抛 `IllegalStateException`，属于接入错误，不静默降级 |

**为什么默认 fail-closed**：幂等失效的代价是重复扣款，服务不可用的代价是一次报错。写接口宁可报错让用户重试，也不能在保护缺失时放行。

## 7. 接入方式

```xml
<dependency>
    <groupId>org.athena</groupId>
    <artifactId>athena-component-idempotent</artifactId>
</dependency>
```

```yaml
spring:
  data:
    redis:
      host: ${REDIS_HOST:127.0.0.1}
      port: ${REDIS_PORT:6379}
```

业务代码只加一行注解；令牌模式的接口再暴露一个 `GET /idempotent/token` 给前端取令牌（实现由业务写，调用 `IdempotentTokenService.issue()`，组件不注册 Controller，避免和业务路径冲突）。

## 8. 测试与验收

按 `TESTING.md` 分层：

| 层次 | 类 | 覆盖点 | 依赖 |
| --- | --- | --- | --- |
| 单元 | `IdempotentAspectTest` | 首次放行、重复 409、异常释放、SpEL 取参、TTL 透传、TOKEN 消费/重放/缺失、fail-open 与 fail-closed | 内存 Store，Mockito |
| 单元 | `IdempotentAutoConfigurationTest` | 默认装配、`enabled=false` 不装配、自定义 Store 覆盖默认 | `ApplicationContextRunner` |
| 集成 | `RedisIdempotentStoreTest` | `SETNX` 并发唯一、TTL 到期、`consume` 只成功一次 | Testcontainers `redis:7.4-alpine` |
| 集成 | `IdempotentIntegrationTest` | 真实 HTTP：同参数两次 → 200/409；令牌两次 → 200/409；TTL 过期后放行 | Testcontainers Redis + 随机端口 |

验收标准（四条同时满足）：

1. 四个测试类全绿，`IdempotentAspectTest` 覆盖上表全部场景。
2. 全量 `mvn -B -Pexamples,extensions clean install` 通过，Checkstyle 与 Spotless 无告警。
3. 真机（本机 Docker）起 `redis:7.4-alpine`，集成测试在真实 Redis 上跑通，不用 mock 顶替。
4. 拒绝响应是 `409` + `{"code":"409","message":"..."}`，与现有 `ResponseControllerAdvice` 一致，前端不需要新协议。

## 9. 后续衔接

- 限流组件复用本组件的 `IdempotentStore` 抽象思路，另建 `RateLimitStore`，不共用 key 前缀。
- 可靠消息的消费端幂等直接用 `IdempotentStore.setIfAbsent("msg:" + msgId, ttl)`，不引入注解切面。
- 熔断降级组件会调用方（order → stock）侧做 fallback，与本组件无耦合。