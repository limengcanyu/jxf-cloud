# 积分入账：同一个 messageId 换了账户或金额

> 状态：设计（未开发）。业务侧第五件，也是「幂等键被复用但请求体变了」这一族的最后一件，
> `athena-point-service`。比前几件多一个约束：**它在消费链路上，不能抛错**。

## 1. 问题

`creditOnce` 的幂等靠 `point_flow.uk_message_id`，撞键即认重复：

```java
if (!pointCreditRepository.insertFlow(messageId, pointCode, count, orderId)) {
    log.info("积分已入账，跳过重复消息：messageId={}, pointCode={}", messageId, pointCode);
    return false;   // 不比参数，只有一行 info
}
```

`messageId` 由订单事件推出来：`order-created:<orderId>`，账户是 `userId`，金额按 `money` 换算。
所以「同一个 `messageId` 配了不同的账户或金额」不是理论问题，它有三个现实来源：

- 改单后重放了同一个 `orderId` 的事件（金额变了）；
- 人工补发时手改了 payload（`userId` 写错、`money` 写错）；
- 上游生产者 bug：把 `orderId` 复用到另一笔订单上。

三种情况下第二笔积分都**静默消失**：余额没变、流水没多一行、日志是 `info` 且不带两边的值。
方向是安全的（少加不多加），但账对不上时没有任何线索指向它——这正是这一族要消掉的东西。

## 2. 口径

身份 = `pointCode` + `count`：

| 字段 | 是否身份 | 说明 |
| --- | --- | --- |
| `pointCode` | 是 | 加给谁，换了人必然不是同一笔 |
| `count` | 是 | 加多少，金额变了就是另一笔 |
| `orderId` | 否 | 来源标注，`messageId` 里已经带了 `orderId`，再比一次是重复 |

一致 → 维持现状：返回 `false`、`result=duplicate`，余额与批次一次都不多改。
不一致 → 同样返回 `false`（**不入账**），但记 `athena.point.credit{result=reused}` 并打一条带两边值的 `WARN`：

```
同一个 messageId 报了另一笔积分，未入账：messageId=order-created:42
  已入账 pointCode=u1 count=7 / 本次 pointCode=u1 count=9
```

## 3. 为什么不抛 409

前面三件（下单、库存扣减、积分扣减、调账）都是 HTTP 入口，抛 409 让调用方自己换号重发。
这里不行：

- 入口是 Kafka 消费者，抛出去就是「这条消息处理失败」，重试**永远**失败（库里那行不会自己变），
  结果是重试耗尽 → 死信 → offset 卡住或跳过，健康的消息被一条脏数据连坐；
- 就算最后进了死信，也没人知道死信里那条和库里那笔差在哪——比现在多绕一圈，信息量没多。

所以这一件的取舍是：**账不动、消费推进、问题可见**。可见性交给指标与日志，不交给异常。

## 4. 读取与改动点

- `PointCreditRepository` 新增 `findFlow(String messageId)`，返回 `StoredFlow(pointCode, count, orderId)`（只在这条重复路径上查，热路径零成本）。
- `PointCreditRepository.insertFlow` 维持现状（撞键返回 false，不掺身份判断）；
  比对放 service 层，仓储只管 SQL。
- `PointServiceImpl.creditOnce` 撞键后：`findFlow` → 比对 → 一致记 `duplicate`，
  不一致记 `reused` + `WARN`，两种情况都返回 `false`。
- 新增指标 `athena.point.credit{result=…}`，闭集三条：`applied`（真入账）、`duplicate`（同参重放）、`reused`（键里装了另一笔）。
- 不加列、不迁移：`point_flow` 现有 `point_code`/`count`/`order_id` 就够比对。
- `findFlow` 拿不到行（理论上撞键必有行，但事务可见性出问题时会这样）按 `duplicate` 处理并留 `WARN`，
  不因为读不到就把消息当新账再记一次。

## 5. 监控

`reused` 一旦非零，说明「同一笔业务被两次不同内容地记账」，是数据问题不是流量问题。
这一件只出指标与日志，不加告警规则——和调账那件同一口径：人工/上游异常的排查靠日志里的两边值，
加一条常驻规则会让告警面板被「改单重放」这类正常运维动作长期点亮。

## 6. 不做

- 不因为参数不一致就冲正/覆盖既有流水：账已成立，改它需要人工调账（`POST /point/adjust` 的 `REPAIR`）；
- 不改 `messageId` 生成规则（`order-created:<orderId>`），也不往里面掺 `userId`/金额——
  掺进去等于把「同号不同参」变成「两个不同的号」，问题只会从可见变成不可见；
- 不动 `GET /point/increase`（调试口，没有 `messageId`，不在这一族里）；
- 不给 `point_flow` 加列、不改 `uk_message_id`。

## 7. 验证计划

1. **单测/IT**（`PointCreditConsumerIntegrationTest`，真实 Kafka + 真实 MySQL）：
   - 同 `messageId` 同参重发 → `false`、余额只加一次、`duplicate=1`；
   - 同 `messageId` 换账户 → `false`、新账户零余额零流水、原流水不变、`reused=1`；
   - 同 `messageId` 换金额 → `false`、余额不变、`reused=1`。
2. **消费链**（同文件，发真实事件）：同 `orderId`、`money` 不同的事件被消费后**不抛**（不进退避/死信）、
   流水仍只有一行、`reused=1`。这条钉住第 3 节的取舍。
3. **变异**：① 比对从「且」改成「或」（只比账户或只比数量）→ 换账户那条红；
   ② `reused` 记成 `duplicate` → 同一条红。

## 8. 已开发并测过（2026-12-22）

- `PointCreditRepository` 新增 `findFlow(messageId)` 与 `StoredFlow(pointCode, count, orderId)`；
  `insertFlow` 不动，比对放在 service（仓储只管 SQL）。
- `PointServiceImpl.creditOnce` 撞键后走 `ensureSameCredit`；新增 `CREDIT_METRIC = athena.point.credit`，
  三条 `result` 闭集；不一致打带两边值的 `WARN`，返回 `false` 不抛。
- 测试：`PointCreditConsumerIntegrationTest` 3 → 5 条（服务层复用 + 消费链重放），模块全量 123 → 125 全绿。
- 顺带修了该测试的两个「跨用例累加」假设：`creditedCount` 与计数器一律用差值断言，不再依赖方法执行顺序。
- 变异两条各自被抓（见第 7 节第 3 点）。
- 未加列、未改 `uk_message_id`、未动 `GET /point/increase`。