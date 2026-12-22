# order.created → 积分入账（point-service）

## 1. 目标与范围

消费侧模板在 `alert-service` 上跑通后（[order-created-consumer.md](order-created-consumer.md)），这一件接入第一个**账务类**消费者：point-service 订阅 `order.created`，按订单金额给用户加积分，并把这条流水落库。

它要回答的问题不是「怎么消费」，而是「消费失败、重复投递、去重键被归档之后，账还会不会错」。

## 2. 与现有同步链路的边界

order-service 有两条下单路径，先划清以免重复入账：

| 路径 | 现有行为 | 本件之后 |
| --- | --- | --- |
| `placeOrder`（正式下单） | 扣库存 → 写订单 → 发 `order.created`，**不调积分** | 积分由本消费者入账，异步唯一来源 |
| `placePoint`（Seata 演示） | 同步 Feign 调 `point/increase`，按传入 `pointCode` 记账，同时也会发事件 | 保留原样：它记的是 `point-1`/`point-2` 这类演示账户，与下面的用户账户不重叠 |

**积分账户维度定为 `point_code = userId`**：一个用户一个积分账户。`placePoint` 传的 `pointCode` 是演示用字符串，不会和用户 id 撞。这条边界必须写进代码注释，否则以后有人看到「既有 Feign 又有消费者」会以为重复扣加。

## 3. 金额换积分

规则单独抽一个类，不散在消费者里：

```
积分 = floor(money)        每 1 元 1 分，向下取整
积分 <= 0 时跳过并记日志   不产生流水，也不建空账户
```

`money` 来自事件里的 `orderMoney`（`count × 5`）。规则以后要改（比如满 100 元双倍），只动这一个类。

## 4. 双重幂等：为什么一层不够

`athena_consumed_message` 只能挡住「近期重复」。归档任务会按 `retention`（默认 7 天）删掉窗口外的去重键——**归档之后同一条消息再出现，去重表认不出来，就会重复加分**。对通知类消息这是可接受的，对账务不行。

所以账务侧的幂等键落在自己的流水表上：

| 层 | 键 | 生命周期 | 挡住什么 |
| --- | --- | --- | --- |
| 消费去重表 | `(consumer, message_id)` | `retention` 天，会被归档 | 短期重复投递、重试、并行实例 |
| 积分流水 `point_flow` | `message_id` 唯一键 | 永久（审计凭证） | 归档后重放、跨版本重放、人工补发 |

入账顺序固定为「先插流水，再改余额」：流水插入撞唯一键就直接返回「已入账」，余额一次都不会多改。

### 4.1 撞键之后要比参数

`uk_message_id` 只能回答「这个号来过没有」，回答不了「这次要记的和上次那笔是不是同一件事」。
`messageId` 由订单事件推出来（`order-created:<orderId>`），改单重放、人工补发手改 payload、上游复用
`orderId` 都会造成「同一个号、不同的账户或金额」，旧实现只打一行 `info` 就跳过，账对不上时没有线索。

撞键后读回已入账流水，比 `pointCode` + `count`（`orderId` 不比，它是来源标注，号里已经带了）：

- 一致 → `athena.point.credit{result=duplicate}`，照旧返回 `false`；
- 不一致 → 不入账，记 `athena.point.credit{result=reused}` 并打 `WARN` 带两边的值，同样返回 `false`。

不一致时不抛异常，是因为入口是 Kafka 消费者：抛出去等于重试必然失败、最后进死信，一条脏数据会连坐
健康的消息。取舍是「账不动、消费推进、问题可见」。指标三条闭集：`applied`、`duplicate`、`reused`；
`reused > 0` 说明同一笔业务被两次不同内容地记账，按日志里的两边值人工核（修正账走 `REPAIR` 调账）。

## 5. 事务边界

一个本地事务里做两件事：

```
INSERT point_flow(message_id, point_code, count, order_id, created_at)   -- 撞键即重复
UPSERT point_tbl(point_code, count)  ON DUPLICATE KEY UPDATE count = count + ?
```

- **不参与 Seata 全局事务**：消费者不是下单链路的 RM，事务由 Kafka offset 之外的本地事务保证；`@GlobalTransactional` 只加在同步入口上。
- **顺序不可换**：先改余额再插流水，一旦插流水失败回滚，余额已经加了——所以流水在前。这也是两件事必须在同一个事务里的原因。
- **offset 在 handler 返回后才提交**：事务提交后、offset 提交前进程崩溃 → 消息重投 → 流水唯一键挡下 → 正常 ack。宁可重投一次，不可漏记一笔。

余额用 `INSERT ... ON DUPLICATE KEY UPDATE` 而不是「先查再改」：新用户第一次入账没有账户行，先查再改会拿到 null；顺带把并发入账的 `count = count + ?` 交给数据库做，避免读改写丢失更新。

## 6. 表结构

新增 `docs/sql/point.sql`：

```sql
CREATE TABLE point_tbl (
  id         INT UNSIGNED NOT NULL AUTO_INCREMENT,
  point_code VARCHAR(64)  NOT NULL,
  count      INT          NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_point_code (point_code)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

CREATE TABLE point_flow (
  id         BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  message_id VARCHAR(128) NOT NULL,
  point_code VARCHAR(64)  NOT NULL,
  count      INT          NOT NULL,
  order_id   INT          NULL,
  created_at DATETIME(3)  NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_message_id (message_id),
  KEY idx_point_code_created (point_code, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
```

`point_tbl` 原来没有 `uk_point_code`（仓库里也没有它的建表脚本，一直是手工库），这次补上——没有唯一键就没法 upsert，并发入账还会插出两个账户行。存量库需要先确认没有重复 `point_code` 再加索引。

去重表仍然按 `docs/sql/reliable-message.sql` 建，同库不同表。

## 7. 配置

```yaml
spring:
  kafka:
    bootstrap-servers: ${KAFKA_BOOTSTRAP_SERVERS:localhost:9092}
    consumer:
      group-id: spring-cloud-point-service
      auto-offset-reset: earliest
  datasource:            # 复用现有 seata_point 库，不新建库
    url: ...
point:
  order-consumer:
    topic: order.created
athena:
  reliable-message:
    dispatch-enabled: false   # 只消费不发消息
```

重试策略与 alert-service 一致：`FixedBackOff(1s, 3)`。差别在失败语义——积分这条重试耗尽后**流水和余额都没落**，属于「丢一笔」而不是「记错一笔」，方向是安全的：宁可少加，不可多加。

## 8. 测试与验收

| 测试类 | 覆盖点 |
| --- | --- |
| `PointRewardRuleTest` | 金额换算：整数、小数向下取整、0 元与负数不产生积分 |
| `OrderCreatedPointConsumerTest` | 事件解析：正常事件调用入账；缺 userId/orderId、非 JSON 一律抛出 |
| `PointCreditConsumerIntegrationTest` | 真实 Kafka + 真实 MySQL：发一条事件 → 余额 = 期望积分、流水恰好一行；重发同一条 → 余额不变；**删掉去重表那一行再重发** → 余额仍不变（证明归档后靠业务唯一键兜住）；同一 `messageId` 换账户/换金额 → 不入账、原账不动、`reused` 计数；同订单改金额重放 → 消费不抛、不错账、`reused` 计数 |

验收标准：

1. 同一条 `messageId` 无论经过去重表还是不经过去重表，余额只加一次；换了账户或金额则不入账，
   原账与流水不动，记 `result=reused` 而不是静默跳过。
2. 新用户首次入账能自动建账户（没有账户行不再 NPE）。
3. 全量 `mvn -B -Pexamples,extensions clean install` 通过。

## 9. 不做的事

- 不做积分扣减、有效期、冻结/解冻：这一件只做「下单加分」一条写入路径。
- 流水查询接口已单独做完（[point-flow-query.md](point-flow-query.md)）；运营对账（按时间段扫全表）仍未做。
- 不引入 Saga/补偿：失败方向是少加，靠重投即可，不需要反向冲正。
- 不改 `placePoint` 的同步语义：它是 Seata 演示路径，等 Seata 那套下线再一起收拾。
