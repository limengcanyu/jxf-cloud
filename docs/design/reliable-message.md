# 可靠消息组件设计

## 1. 背景与目标

跨服务调用有两类：一类要求「立刻知道结果」（查询、校验），走 Feign；另一类只要求「最终一定会发生」（扣积分、发通知、异步写台账），走消息。后者真正的难点不在发送，而在**发送与本地事务的一致性**：本地事务提交了但消息没发出去，或者消息发出去了本地事务回滚，都会留下对不上的数据。

目标是给业务服务一个不需要引入 MQ 事务特性的可靠投递实现：

- 业务写库和写消息在**同一个本地事务**里完成，事务提交则消息一定在 outbox 表里，回滚则一起消失。
- 后台按固定间隔扫表投递，失败按指数退避重试，超过上限转死信并保留现场，不无限重试拖垮数据库。
- 消费端按 `messageId` 去重，重复投递只执行一次业务；业务抛异常时释放去重标记，允许下一次重投补上。
- 多实例部署下不会重复扫描同一条消息（`FOR UPDATE SKIP LOCKED` + 投递中状态）。

**非目标**：

- 不实现 MQ 本身。`MessageSender` 是 SPI，默认实现只写日志，接 Kafka / RocketMQ 时由服务侧提供实现，组件不绑定任何中间件。
- 不用 RocketMQ 事务消息、Kafka 事务。它们是另一条路线（MQ 侧回查 / 事务协调），要求业务代码绑定具体 MQ，与「组件中立」冲突。
- 不做消息顺序保证与广播语义，outbox 表按主键顺序投递，仅此而已。

## 2. 方案对比

| 方案 | 一致性 | 对业务的侵入 | 结论 |
| --- | --- | --- | --- |
| 先写库再发消息 | 库成功、消息失败即丢消息 | 无 | 不可用 |
| 先发消息再写库 | 消息到了、库回滚，下游多算一次 | 无 | 依赖消费端兜底，不推荐 |
| MQ 事务消息 | 强 | 业务代码绑 MQ，需要实现回查接口 | 引入 MQ 依赖，违背组件中立 |
| 本地消息表（outbox） | 最终一致，事务内落表 | 一次 insert，成本可接受 | **采用** |

outbox 的代价是「消息投递至少一次」而不是「恰好一次」，所以消费端去重是配套的必需项，不是可选优化。

## 3. 表结构

脚本落在 `docs/sql/reliable-message.sql`，服务侧建库时执行一次。

```sql
CREATE TABLE athena_outbox_message
(
    id            BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    message_id    VARCHAR(64)  NOT NULL COMMENT '业务消息唯一 ID，消费端幂等键',
    topic         VARCHAR(128) NOT NULL COMMENT '业务主题，由 MessageSender 解释',
    payload       LONGTEXT     NOT NULL COMMENT '消息体，调用方自行序列化',
    status        VARCHAR(16)  NOT NULL COMMENT 'PENDING / SENDING / SENT / FAILED',
    owner         VARCHAR(128) NULL COMMENT '当前投递实例，用于回收僵死任务',
    retry_count   INT          NOT NULL DEFAULT 0,
    next_retry_at DATETIME(3)  NOT NULL COMMENT '最早可再次投递时间',
    last_error    VARCHAR(512) NULL,
    created_at    DATETIME(3)  NOT NULL,
    updated_at    DATETIME(3)  NOT NULL,
    UNIQUE KEY uk_message_id (message_id),
    KEY idx_status_next_retry (status, next_retry_at)
) COMMENT '本地消息表';

CREATE TABLE athena_consumed_message
(
    id          BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    consumer    VARCHAR(128) NOT NULL COMMENT '消费方标识，通常是服务名+处理器名',
    message_id  VARCHAR(64)  NOT NULL,
    consumed_at DATETIME(3)  NOT NULL,
    UNIQUE KEY uk_consumer_message (consumer, message_id)
) COMMENT '消费去重表';
```

`uk_message_id` 让「同一次业务只产生一条消息」在数据库层面成立；`idx_status_next_retry` 是扫描索引，只走 `(status, next_retry_at)` 前缀，避免全表扫。

## 4. 模块与依赖

新增 `components/athena-component-reliable-message`，坐标 `org.athena:athena-component-reliable-message`，版本由 `athena-bom` 管理。

```
com.spring.cloud.common.message
├── model/OutboxMessage.java             消息实体（record）
├── model/OutboxStatus.java              PENDING / SENDING / SENT / FAILED
├── store/OutboxStore.java               存储 SPI
├── store/JdbcOutboxStore.java           JdbcTemplate 实现，含加锁扫描
├── transport/MessageSender.java         投递 SPI
├── transport/LoggingMessageSender.java  默认实现：只记日志，接 MQ 时覆盖
├── core/OutboxMessagePublisher.java     事务内写 outbox
├── core/OutboxDispatcher.java           一次扫描 + 投递 + 重试决策
├── core/DispatchResult.java             成功/重试/死信计数
├── core/OutboxDispatchScheduler.java    SmartLifecycle 单线程定时驱动
├── consumer/MessageDeduplicator.java    消费去重 SPI
├── consumer/JdbcMessageDeduplicator.java
├── consumer/ReliableMessageConsumer.java 去重 + 异常释放
└── config/                              属性 + 自动装配
```

依赖：`athena-common-core`、`spring-boot-starter-jdbc`。不依赖 Redis，也不依赖幂等组件——去重表跟着 outbox 走同一个库，少一个中间件就少一种故障模式；幂等组件的 `IdempotentStore` 语义相近但键在 Redis，TTL 到期即失效，不适合当消息去重的长期记录。

## 5. 执行时序

生产侧：

```
@Transactional 业务方法
  ├── 更新订单状态            ← 本地事务
  └── publisher.publish(...)  ← INSERT athena_outbox_message（同一事务）
COMMIT
```

投递侧（每个实例一个线程，默认 5 秒一轮）：

```
claim:  SELECT ... WHERE (status='PENDING' AND next_retry_at<=now)
                     OR (status='SENDING' AND updated_at<=now-lockTimeout)
        ORDER BY id LIMIT n FOR UPDATE SKIP LOCKED
        → UPDATE status='SENDING', owner=#{instance}, updated_at=now
for each:
    sender.send(message)
        成功 → markSent
        失败 → retry_count+1；未到上限则 status='PENDING'、next_retry_at=now+backoff
                            到达上限则 status='FAILED'、保留 last_error
```

消费侧：

```
deduplicator.markConsumed(consumer, messageId)
    false → 已处理过，直接返回
    true  → 执行 handler；抛异常则 remove 标记并向上抛，等下一次重投
```

## 6. 失败策略

| 场景 | 处理 | 理由 |
| --- | --- | --- |
| 投递抛异常 | 指数退避重试，初始 5s，翻倍，上限 5 分钟 | 下游抖动通常几十秒内恢复，退避避免打爆 |
| 超过最大重试次数（默认 5） | 置 `FAILED`，保留 `last_error`，不再自动重试 | 无限重试会占满扫描批次，死信需要人介入 |
| 投递中实例崩溃 | `SENDING` 超过 `lock-timeout`（默认 60s）被其它实例回收重投 | at-least-once 语义，靠消费端去重兜底 |
| 消费重复 | 去重表唯一键挡住 | 投递是至少一次，去重必须成立 |
| 消费业务异常 | 删除去重标记后抛出 | 让下一次重投能真正重跑业务 |
| 表不存在 | 启动不报错，投递轮次记 `Error` 日志 | 组件不该因为建表脚本没执行就阻断整个服务启动 |

## 7. 配置项

前缀 `athena.reliable-message`，全部有默认值：

| 配置 | 默认 | 说明 |
| --- | --- | --- |
| `enabled` | `true` | 总开关 |
| `outbox-table` | `athena_outbox_message` | 表名，只允许字母数字下划线 |
| `consumed-table` | `athena_consumed_message` | 去重表名 |
| `batch-size` | `50` | 单轮最多投递条数 |
| `max-retry` | `5` | 超过即转死信 |
| `initial-backoff` | `5s` | 首次重试间隔 |
| `max-backoff` | `5m` | 退避上限 |
| `dispatch-interval` | `5s` | 扫描间隔 |
| `dispatch-enabled` | `true` | 只消费不发消息的服务置 false，不起投递定时器 |
| `lock-timeout` | `60s` | `SENDING` 僵死回收阈值 |
| `instance-id` | 主机名+随机串 | 记录在 `owner`，便于定位是哪台在投 |
| `admin.enabled` | `false` | 是否暴露 `/actuator/outbox` |
| `archive.enabled` | `false` | 是否启用去重表归档，见第 11 节 |

## 8. 测试与验收

| 测试类 | 覆盖点 |
| --- | --- |
| `JdbcOutboxStoreTest` | Testcontainers MySQL：写入即 PENDING；到点可被 claim 且状态转 SENDING；未到 `next_retry_at` 不被扫到；`markSent` 后不再被扫；`markRetry` 累加次数并推后时间；`markDead` 置 FAILED |
| `OutboxDispatcherTest` | 内存 Store + 假 Sender：成功 → SENT；抛异常 → 次数 +1、回 PENDING、`next_retry_at` 推后；达到上限 → FAILED；单条失败不影响同批其它消息 |
| `JdbcMessageDeduplicatorTest` | Testcontainers MySQL：首次 true、重复 false、不同 consumer 各自独立、`remove` 后可重新消费 |
| `ReliableMessageConsumerTest` | 假去重器：重复消息不执行 handler；handler 抛异常时去重标记被清掉 |
| `ReliableMessageAutoConfigurationTest` | `ApplicationContextRunner`：有 DataSource 时装配齐全；`enabled=false` 全不装配；无 DataSource 不装配 |
| `OutboxIntegrationTest` | Testcontainers MySQL + 完整上下文：publish 后表里有 PENDING；dispatch 一次后 Sender 收到且状态 SENT；Sender 首次抛异常时第二次 dispatch 重投成功且计数为 2 |

验收标准：

1. 集成测试跑真实 MySQL，覆盖「事务内写入 → 扫描 → 投递 → 标记」全链路，不用 mock 顶替存储语义。
2. 全量 `mvn -B -Pexamples,extensions clean install` 通过，Checkstyle / Spotless 无告警。
3. 多实例安全由 `FOR UPDATE SKIP LOCKED` 保证，`JdbcOutboxStoreTest` 里用两条连接并发 claim 验证不重复。
4. 组件不引入 Redis、MQ 客户端依赖，装到哪个服务都不会改变它的启动条件。

## 9. 后续衔接

- 接真实 MQ：在服务侧提供 `MessageSender` 实现（Kafka `KafkaTemplate` / RocketMQ `DefaultMQProducer`），组件侧不改。
- 死信重投：`FAILED` 只保留现场，运维曾靠 SQL 改回 `PENDING`；现已设计管理端点，见第 10 节。
- 消费去重表清理：去重记录会持续增长，需要按 `consumed_at` 定期归档，属于运维脚本范畴，暂未纳入组件。
- 网关层限流（`RequestRateLimiter`）仍待做，与消息组件互不影响。

## 10. 死信重投管理端点（设计）

### 10.1 问题

`FAILED` 是终态，扫描器不再碰它。现在唯一的恢复手段是运维登录数据库执行：

```sql
UPDATE athena_outbox_message SET status='PENDING', retry_count=0, next_retry_at=NOW(3) WHERE id=?;
```

三个问题：手工改库容易改错字段（漏掉 `owner` 清空会让记录被当成僵死任务提前回收）、没有审计痕迹、批量处理多条时无法知道「哪些已经重投过」。

### 10.2 形态选择

| 方案 | 暴露方式 | 安全边界 | 结论 |
| --- | --- | --- | --- |
| 业务 `@RestController` | 走服务业务端口，需要自己写鉴权 | 与业务接口同一套鉴权，误暴露风险高 | 不采用 |
| 独立管理服务 | 单独部署 | 最干净，但要新服务 + 新配置 | 过重 |
| Actuator `@Endpoint` | `management.endpoints.web`，默认不暴露 | 复用 actuator 的暴露开关与安全策略 | **采用** |

选 Actuator 的理由：重投是运维动作，不是业务能力；Actuator 天然有「默认不暴露、要显式 `exposure.include` 才开」的约定，还能在 Spring Boot Admin 里看到；组件不必因此引入 `spring-boot-starter-web`。

`@Endpoint` 类只依赖 `spring-boot-actuator`，装配条件写成 `@ConditionalOnClass(name = "org.springframework.boot.actuate.endpoint.annotation.Endpoint")`，服务没装 actuator 时静默不装配，而不是启动失败。

### 10.3 端点契约

id 定为 `outbox`，最终路径 `/actuator/outbox`。

**读**（`@ReadOperation`，GET `/actuator/outbox`）

返回各状态计数与最近死信摘要，不返回 `payload` 全文：

```json
{
  "pending": 12, "sending": 0, "sent": 3481, "failed": 3,
  "deadLetters": [
    {"id": 91, "messageId": "ord-20261210-0007", "topic": "point.increase",
     "retryCount": 5, "lastError": "ConnectException: Connection refused", "updatedAt": "2026-12-10T14:02:11Z"}
  ]
}
```

`payload` 可能带手机号、金额等敏感字段，运维要靠它排查时用 `messageId` 去业务库查，不在管理端点整段吐出。死信摘要最多 `limit` 条，默认 20，上限 100。

**写**（`@WriteOperation`，POST `/actuator/outbox`）

```json
{"messageIds": "ord-20261210-0007,ord-20261210-0008"}
```

也可以按条数批量捞：

```json
{"replayAllDead": true, "limit": 50}
```

`messageIds` 用逗号分隔而不是数组：actuator 的写操作参数按「一个参数一个值」绑定，数组需要额外自定义转换器；逗号分隔在 `curl` 和 JMX 下都直接可用。业务侧生成消息 ID 时已限定不含逗号。

两种写法互斥，同时传 `messageIds` 与 `replayAllDead` 直接拒绝，避免「以为只重投三条、实际全表重投」。

参数在 Boot 4 里必须标 `org.springframework.lang.Nullable` 才是可选的——actuator 用 `Nullness.forParameter` 判断必填，不标就要求三个参数全部出现在请求里，否则 400 `Missing parameters`。这一点在实现时踩过，写在这里免得后来的改动把注解删掉。

返回 `{"requested": 2, "replayed": 2}`。`replayed < requested` 表示命中的记录已不是 `FAILED`（比如别人先重投了），不算错误。

**不提供删除操作**。删掉死信就丢了现场，需要清理时走 SQL 归档流程，不在组件里给一键删除的口子。

### 10.4 重投的语义

`FAILED → PENDING` 的那次 `UPDATE` 带三个条件，保证幂等与正确性：

```sql
UPDATE athena_outbox_message
   SET status='PENDING', retry_count=0, next_retry_at=?, owner=NULL, last_error=NULL, updated_at=?
 WHERE status='FAILED' AND message_id IN (...);
```

- `WHERE status='FAILED'`：重复调用第二次影响 0 行，不会把正在投递的记录打回队列。
- `retry_count=0`：重投等于给这条消息一次新的生命，重新按 5s 起退避。代价是「人工可以无限重投」，所以每次重投都记一条 `INFO` 日志（操作人、条数、messageId 列表）。
- `owner=NULL`、`last_error=NULL`：把上一次的现场清干净，避免残留 owner 被当成 `SENDING` 僵死任务。
- `message_id` 不变：消费端去重键仍是同一个，已经消费成功的消息重投后会被去重表挡掉，不会重复执行业务。

`SKIP LOCKED` 那套抢占逻辑不用改，重投只是把记录放回「可扫」集合，下一轮扫描自然接上。

**审计怎么记**

Actuator 端点默认没有业务用户上下文，硬造一个「操作人」字段会变成摆设。只记三样真正可信的东西：触发时间、`replayed` 条数、命中的 `messageId` 列表（超过 50 条只记前 50 条 + 总数）。如果部署侧启用了 actuator 的安全认证，再顺带记 `Principal#getName()`，拿不到就是 `anonymous`。

### 10.5 可观测量

死信最大的问题是「没人知道它出现了」。只靠端点被人打开才可见，等于没有运维价值，所以配套两个 Micrometer Gauge：

| 指标 | 含义 | 建议告警 |
| --- | --- | --- |
| `athena.outbox.pending` | 当前待投递条数 | 持续 10 分钟 > 1000：投递可能卡住 |
| `athena.outbox.dead` | 当前死信条数 | > 0 持续 30 分钟：需要人介入 |

实现方式：`MeterBinder` 里注册两个 `Gauge`，查询走 `countByStatus()`，加 5 秒本地缓存——否则每次 Prometheus 抓取都打一遍 `GROUP BY`。`micrometer-core` 用 `@ConditionalOnClass` 守着，服务没装 micrometer 就不注册，不影响启动。

告警规则加到 `deploy/monitoring/` 的 Prometheus 规则文件里，复用现有告警通道（`athena-alert-service` 接 Grafana webhook）。

### 10.6 安全边界

三道闸，默认全部关着：

1. `athena.reliable-message.admin.enabled` 默认 `false`，不开就没有这个 Bean。
2. actuator 本身要 `management.endpoints.web.exposure.include` 显式列出 `outbox` 才可访问；现有默认是 `health,info,metrics,prometheus`（见 `athena-common.yml`），不含 `outbox`。
3. **网关这条不用改**。核对了网关配置：`AuthGlobalFilter`、`GatewayRateLimitFilter` 都是 `GlobalFilter`，只在命中路由的交换上执行；而路由是按业务前缀显式配的（`/order/**` → order-service 等四条，见 [网关路由](gateway-routes.md)），没有一条覆盖 `/actuator/**`。所以 `/actuator/outbox` 经网关根本匹配不到路由，直接 404，`athena.gateway.auth.whitelist` 里的 `/actuator/**` 是一条从未生效的配置。

结论：**不动白名单**。改它没有安全收益，反而会让「哪些 actuator 路径需要 token」变成一个新的、没人验证过的行为。真正的保护靠第 1、2 道闸。

生产再叠一层：管理端点单独开 `management.server.port`，只在内网可达。这样管理面和业务面在网络层就分开了，比在鉴权过滤器里打补丁干净。

### 10.7 存储层扩展

`OutboxStore` 增加三个方法（默认实现放在 `JdbcOutboxStore`，`OutboxDispatcher` 的接口不变）：

| 方法 | 用途 |
| --- | --- |
| `Map<OutboxStatus, Long> countByStatus()` | 读端点统计 |
| `List<OutboxMessage> findDead(int limit)` | 读端点死信摘要，按 `updated_at` 倒序 |
| `int replayDead(Collection<String> messageIds, Instant now)` | 重投，返回实际影响行数 |

端点没有单独的 `replayAllDead` 存储方法：批量重投由端点先 `findDead(limit)` 取 messageId 再交给 `replayDead`，这样「requested / replayed」两个数字语义一致（`requested` 是本次捞到的条数，`replayed` 是真正放回队列的条数）。

`OutboxStore` 是 SPI。为了不让外部自实现编译不过，这三个方法在接口里声明为 `default`，默认抛 `UnsupportedOperationException`，由 `JdbcOutboxStore` 覆盖提供真实实现。端点捕获该异常后返回 `{"supported": false}`，语义是「你的存储实现还不支持管理端点」，而不是 500。

### 10.8 测试与验收

| 测试类 | 覆盖点 |
| --- | --- |
| `OutboxAdminEndpointTest` | Testcontainers MySQL：造 1 条 `FAILED` → 读端点统计正确、摘要含该条且不含 `payload`；按 `messageId` 重投 → 状态 `PENDING`、`retry_count=0`、`owner` 与 `last_error` 为 null、`next_retry_at` 不晚于当前；紧接着 `dispatchOnce` 能把它投成 `SENT`；重复重投返回 `replayed=0` 且状态不变；`replayAllDead` 只动 `FAILED`，`PENDING`/`SENT` 不受影响；参数互斥与缺参被拒绝；存储实现不支持时降级为 `supported=false` |
| `ReliableMessageAdminAutoConfigurationTest` | `ApplicationContextRunner`：默认无端点 Bean；`admin.enabled=true` 装配；`FilteredClassLoader` 隐藏 actuator 包时静默跳过；有/无 Micrometer 时指标的注册与跳过 |
| `OutboxMetricsTest` | `SimpleMeterRegistry` + 假 Store：两个 Gauge 数值与 `countByStatus()` 一致；缓存窗口内只查一次库；TTL 过期后重查；存储不支持时恒为 0 |
| `OutboxAdminHttpTest` | 真实 Tomcat + 真实 actuator：`GET /actuator/outbox` 返回 200 且响应体不含 `payload`；`POST` 带 `{"messageIds":"http-dead"}` 后库里状态变 `PENDING` |
| `OutboxAdminHttpDisabledTest` | 即使 `exposure.include` 写了 `outbox`，`admin.enabled` 默认 false 时该路径仍是 404 |
| 既有 26 个用例 | 保持全绿，重投不改变原有状态机 |

HTTP 层不测「actuator 自己怎么映射路由」，但「端点有没有真的挂上去」必须起容器验一次：路径拼错、exposure 名字写错、参数绑定规则变化，都只有真实 HTTP 才暴露。上面两个 HTTP 用例就是为这个加的。

验收标准：

1. `OutboxAdminEndpointTest` 全绿，重投后能被真实调度器投出去（不是只改状态就算完）。
2. 默认配置下 `/actuator/outbox` 不可访问（404），显式开启后才可用。
3. `/actuator/outbox` 经网关访问返回 404（无路由匹配），不经网关按曝光配置生效。
4. 全量 `mvn -B -Pexamples,extensions clean install` 通过。

### 10.9 改动清单（预估）

- `components/athena-component-reliable-message`：新增 `admin/OutboxAdminEndpoint.java`、`metrics/OutboxMetrics.java`，`ReliableMessageProperties` 加 `admin` 子配置（`enabled` / `dead-letter-limit` / `replay-limit`），`OutboxStore` 加三个 `default` 方法，`JdbcOutboxStore` 实现；`pom.xml` 加 `spring-boot-actuator`、`micrometer-core`（optional）与测试期 `spring-boot-starter-web`、`spring-boot-starter-actuator`。
- `deploy/monitoring/prometheus`：新增 `rules/athena-outbox.yml`（死信 30 分钟、积压 10 分钟两条告警），`prometheus.yml` 加 `rule_files`。
- 网关：**不改**，理由见 10.6 第 3 点。
- 文档：本节、第 9 节、`docs/design/README.md`、`TESTING.md`。

### 10.10 不做的事

- 不做定时自动重投死信。死信意味着下游已经连续失败 5 次，自动重投只会把同样的问题再演一遍，必须有人的判断。
- 不做消息内容编辑后再重投。改 payload 等于伪造一条新消息，语义上应走业务补偿接口。
- 不做消费去重表清理——它在本篇第 11 节单独设计，因为它有「清理本身会削弱去重」的特殊语义，不适合混在管理端点里。

## 11. 消费去重表归档（设计）

### 11.1 问题

`athena_consumed_message` 每消费一条消息就插一行，只增不减。下单、积分这类服务一天几万条很常见，一年就是千万级，直接影响两件事：

- 唯一索引 `uk_consumer_message` 变大，每次 `INSERT` 的冲突检测变慢，消费延迟上升；
- 全量 `SELECT`/备份耗时增长，`mysqldump` 和从库延迟都跟着涨。

### 11.2 关键约束：删掉的键不再去重

这是这件事唯一需要想清楚的地方：**去重表是「最近一段时间见过哪些消息」的窗口，不是永久账本**。删掉一行，等于宣布「这条消息如果再出现，就当新消息处理」。所以保留窗口不能短于消息可能被重投的最长间隔：

| 重投来源 | 最长间隔 |
| --- | --- |
| Kafka 消费失败后客户端重试 | 分钟级（`DefaultErrorHandler` 的退避） |
| 消费组 rebalance 导致的重复投递 | 分钟级 |
| 人工从 DLT / 死信重新投递 | **小时级到天级，取决于运维节奏** |
| outbox 死信重投（`/actuator/outbox`） | 同上 |

因此默认保留 **7 天**，而不是 1 小时。窗口太短会把「人工补投」变成重复入账；窗口太长表照样膨胀。7 天是这两者的折中，需要按业务对「重复入账」的容忍度调。

### 11.3 方案：按时间分批删，跟随投递器的时间语义

```sql
DELETE FROM athena_consumed_message WHERE consumed_at < ? LIMIT 1000
```

一轮最多删 `max-batches × batch-limit` 行（默认 20 × 1000 = 2 万），删不满一批就提前结束。理由：

- **不带 LIMIT 的 DELETE 会锁住大范围行**，长事务把从库延迟和 binlog 一起推高；分批删除每批几百毫秒，主从都可接受。
- **不按主键区间删**。`id` 连续但 `consumed_at` 不保证单调（并发写入、时钟回拨），按时间条件更贴近语义；代价是需要一个 `consumed_at` 索引。
- **不建分区、不做定时任务框架**。`SmartLifecycle` + 单线程调度已经够用，与 `OutboxDispatchScheduler` 同一套路，不额外引入 `@EnableScheduling` 或 XXL-Job。

删除条件是 `consumed_at < now - retention`，与 `OutboxDispatcher` 的退避、`lock-timeout` 一样，时间一律来自应用侧 `Instant`，不依赖数据库 `NOW()`——多实例时钟漂移时行为仍可解释。

### 11.4 索引与存量升级

`docs/sql/reliable-message.sql` 给去重表补 `KEY idx_consumed_at (consumed_at)`。新环境建表即带索引；**存量环境不会自动加**，需要执行一次：

```sql
ALTER TABLE athena_consumed_message ADD INDEX idx_consumed_at (consumed_at);
```

没有这个索引时 `DELETE ... WHERE consumed_at < ? LIMIT ?` 会全表扫描，第一批就要几秒。脚本保持 `CREATE TABLE IF NOT EXISTS` 不变，避免把「自动改线上表结构」做成组件的默认行为。

### 11.5 配置项

| 配置 | 默认 | 说明 |
| --- | --- | --- |
| `athena.reliable-message.archive.enabled` | `false` | 归档会删数据，默认关闭，显式打开 |
| `archive.retention` | `7d` | 保留窗口，短于人工补投的最长间隔就会重复入账 |
| `archive.interval` | `1h` | 扫描间隔 |
| `archive.batch-limit` | `1000` | 单批删除行数 |
| `archive.max-batches` | `20` | 单轮最多批数，防积压时一轮跑太久 |

默认关闭的理由和死信端点一致：**删数据是运维动作**，装上组件不等于同意删。打开后每轮最多删 2 万行，积压再大也是分摊到多个小时里慢慢消化。

### 11.6 可观测

每轮删除数大于 0 时记一条 INFO（`表名 / cutoff / 删除行数`），异常记 ERROR 并且不让线程死掉。没有加 Micrometer 计数器：一个清理任务真正要看的信号是「有没有在删、删除是否失败」，日志 + 告警规则足够；为它引一条指标要额外在调度器里嵌 Micrometer 依赖，而本模块的 Micrometer 一直是可选依赖。

### 11.7 测试与验收

| 测试类 | 覆盖点 |
| --- | --- |
| `ConsumedMessageArchiverTest` | 真实 MySQL：只删窗口外的行，窗口内的行不动；返回删除行数；超过单批大小时分多批删完；`max-batches` 上限生效（一轮不会删超）；删掉的键再次 `markConsumed` 返回 true（把「归档＝窗口滑动」这个语义钉死） |
| `ConsumedMessageArchiveAutoConfigurationTest` | `ApplicationContextRunner`：默认不装配归档器与调度器；`archive.enabled=true` 时都装配；`retention` / `interval` 正确绑定 |

验收标准：

1. 归档器在真实 MySQL 上行为正确，且**默认配置下不会装配**（`enabled=false`）。
2. `max-batches × batch-limit` 是单轮删除上限，积压不会让一轮跑成分钟级长事务。
3. 全量 `mvn -B -Pexamples,extensions clean install` 通过。

### 11.8 改动清单（预估）

- `components/athena-component-reliable-message`：新增 `consumer/ConsumedMessageArchiver.java`、`consumer/ConsumedMessageArchiveScheduler.java`；`ReliableMessageProperties` 加 `archive` 子配置；`ReliableMessageAutoConfiguration` 加一个 `@ConditionalOnProperty` 的嵌套装配块；`JdbcMessageDeduplicator` 抽出表名校验供归档器复用。
- `docs/sql/reliable-message.sql` 补 `idx_consumed_at`。
- 文档：本节、`docs/design/README.md`「还没做的」、`TESTING.md`。

### 11.9 不做的事

- 不做「归档到历史表」：去重只需要近期窗口，历史行没有任何查询价值，搬走只是换张表继续膨胀。
- 不做按分区 drop：MySQL 分区表需要主键包含分区键，会改动现有主键结构与所有查询，收益不抵成本。
- 不动 outbox 表：已投递的 outbox 记录是审计线索，清理策略应由业务决定（例如只保留 30 天 `SENT`），不放进这个「消费侧」组件。
