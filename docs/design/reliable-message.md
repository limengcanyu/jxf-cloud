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
| `lock-timeout` | `60s` | `SENDING` 僵死回收阈值 |
| `instance-id` | 主机名+随机串 | 记录在 `owner`，便于定位是哪台在投 |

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
- 死信重投：当前只保留 `FAILED` 现场，运维用 SQL 改回 `PENDING` 即可；后续可加管理端点批量重投。
- 消费去重表清理：去重记录会持续增长，需要按 `consumed_at` 定期归档，属于运维脚本范畴，暂未纳入组件。
- 网关层限流（`RequestRateLimiter`）仍待做，与消息组件互不影响。