# 积分有效期与过期（point-service）

## 1. 目标与问题

现在积分是一个混在一起的数：`point_tbl.count` 是余额，`point_flow` 是变动明细。没有任何一处记录「这批积分什么时候过期」。

一旦要支持过期，现有模型直接失效：

- 余额 300 可能来自三批积分（100 分 2026 年到期、200 分 2027 年到期），过期时该扣哪 100 分？没有依据。
- 先入先出还是先过期先出？不同选择对用户价值不同，但表里没有批次信息，两种都算不出来。
- 过期要写一条负数流水冲减余额，否则对账立刻报差异；但没有「哪一批被冲掉」的记录，事后无法解释。

所以这一件必须先动数据模型：**把「余额」拆成「批次」，余额是批次剩余量之和**。

## 2. 数据模型

新增 `point_lot`（积分批次）：

```sql
CREATE TABLE IF NOT EXISTS point_lot
(
    id          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    point_code  VARCHAR(64) NOT NULL,
    message_id  VARCHAR(128) NOT NULL COMMENT '来源流水，一笔入账一个批次',
    count       INT         NOT NULL COMMENT '本批总量，正数',
    remaining   INT         NOT NULL COMMENT '本批剩余，扣减/过期后减少，不会小于 0',
    expire_at   DATETIME(3) NULL COMMENT '到期时间，NULL 表示永不过期',
    created_at  DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_lot_message (message_id),
    KEY idx_point_expire (point_code, expire_at),
    KEY idx_expire (expire_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='积分批次';
```

三个约束：

- `uk_lot_message`：一笔入账只生成一个批次，重复入账不会重复建批；
- `remaining` 与 `count` 分开：`count` 是凭证，`remaining` 会变，混成一个字段就查不出「这批当初给了多少」；
- `expire_at` 允许 NULL：存量数据与「永久积分」都靠它表达。

不变量：`point_tbl.count = SUM(point_lot.remaining)`，且 `SUM(point_lot.remaining) = SUM(point_flow.count)`。三条数必须一致，对账加第三条检查（第 7 节）。

## 3. 入账改造

`creditOnce` 在一个事务里做三件事，顺序不变，只多一步：

1. `INSERT point_flow`（幂等键不变）；
2. `INSERT point_lot(message_id, count, remaining = count, expire_at = now + ttl)`；
3. `increaseBalance`。

`expire_at` 由配置 `athena.point.lot.ttl` 决定（默认 `365d`），`ttl <= 0` 表示永久。用「入账时间 + ttl」而不是「自然年年底」，是因为前者可解释、可测；按自然年会让 12 月 31 日入账的积分第二天就过期。

ttl 放在 `athena.point.lot` 而不是 `athena.point.expiry`：它是批次的属性，入账时就要用，与过期任务是否开启无关——过期任务默认关闭时，批次照样按 ttl 生成。

## 4. 扣减改造

`deductOnce`/`PointDeductService` 在扣余额之外，还要按**先到期先扣**消耗批次：

```sql
SELECT id, remaining FROM point_lot
WHERE point_code = ? AND remaining > 0
ORDER BY expire_at IS NULL, expire_at, id
FOR UPDATE
```

- `expire_at IS NULL` 排在最后：永不过期的积分最后才动，对用户最有利；
- 同一到期时间按 `id` 升序，保证顺序稳定；
- `FOR UPDATE` 锁批次行，防两笔扣减同时消耗同一批。

然后逐批 `UPDATE point_lot SET remaining = remaining - ? WHERE id = ?`，扣够为止，再执行原来的 `point_tbl` 条件更新。批次消耗与余额扣减同一事务，任一失败全回滚。

这里不改扣减接口的语义：仍然是「余额不够就 409 不扣」，批次只是记账颗粒度。

## 5. 过期任务

`PointExpireScheduler`（`SmartLifecycle`，仿对账任务，单线程定时）：

1. 查到期批次：`SELECT id, point_code, remaining FROM point_lot WHERE expire_at <= NOW() AND remaining > 0 ORDER BY id LIMIT ?`；
2. 每批一个事务：`UPDATE point_lot SET remaining = 0 WHERE id = ? AND remaining = ?`（乐观校验，别人先改了就跳过）→ 写负数流水 `message_id = 'point-expire:' + lotId`、`count = -remaining` → `UPDATE point_tbl SET count = count - remaining WHERE point_code = ? AND count >= remaining`。

注意第 2 步最后一句的条件更新：如果余额已经小于该批剩余（说明账已经乱了），不能把余额扣成负数，此时**跳过并记 ERROR**，留给对账处理。过期任务不应该成为新的数据破坏源。

为什么用流水做幂等：`point-expire:<lotId>` 与订单入账、扣减共用 `uk_message_id`，任务重跑不会重复冲减。

配置：

| 配置 | 默认 | 说明 |
| --- | --- | --- |
| `athena.point.expiry.enabled` | `false` | 过期任务开关，默认不动数据 |
| `athena.point.expiry.interval` | `1h` | 扫描间隔 |
| `athena.point.expiry.batch-size` | `200` | 单轮最多处理多少批 |
| `athena.point.lot.ttl` | `365d` | 新入账积分的有效期，`<=0` 表示永久（独立于本任务开关） |

部署：k8s 清单里 `athena-point` 的容器 env 显式打开 `ATHENA_POINT_EXPIRY_ENABLED=true`（与对账一起），没写进共享 ConfigMap `athena-env`——那会让网关、用户服务也带上无关开关。打开前必须完成第 6 节的批次回填，否则余额有、批次没有的账户会被对账第三条检查持续报出来。

指标：`athena.point.expire.expired{lot}`（Counter，过期扣掉的积分总量）与 `athena.point.expire.failed`（Counter，条件更新未命中）。前者用于观察「过期是不是突然变多」，后者大于 0 说明账已经不平，靠对账告警。

## 6. 存量兼容

上线时 `point_lot` 是空表，而 `point_tbl` 已有余额。两种做法：

- 按历史流水逐条回填批次：`INSERT ... SELECT point_code, message_id, count, count, NULL FROM point_flow`。
- 每个账户按当前余额建一个批次。
- 不回填，只对上线后新入账建批。

必须回填：否则 `SUM(remaining) = 0` 而余额是 300，对账第三条检查立刻全线告警。

但**不能逐条回填流水**：账户只要发生过一次扣减，正流水合计就大于余额（入 100 扣 30，正流水合计 100、余额 70），回填后批次合计 100 与余额 70 仍然对不上。所以按账户建一个 `remaining = 余额` 的永不过期批次：

```sql
INSERT INTO point_lot(point_code, message_id, count, remaining, expire_at, created_at)
SELECT p.point_code, CONCAT('point-backfill:', p.point_code), p.count, p.count, NULL, NOW(3)
FROM point_tbl p
WHERE p.count > 0
  AND NOT EXISTS (SELECT 1 FROM point_lot l WHERE l.point_code = p.point_code);
```

注意条件按 **账户** 判断而不是按 `message_id` 判断：按 `message_id` 只挡得住「重复回填」，挡不住「有部分批次但余额更多」的账户——那种情况回填会凭空多出一批，把本来就不平的账盖成平的。只剩「完全没有批次的账户」才补，已经被对账报出来的差额交给人判断（`REPAIR` 只修余额对流水，不动批次）。

代价是老积分不再有「哪笔入账对应哪批」的粒度——它们本来也没有到期时间，用不上这个粒度。回填的可执行版本是 `deploy/kubernetes/45-point-backfill.yaml`（ConfigMap 装 SQL + 一次性 Job），部署时 `kubectl apply` 跑一次，日志里会打印回填后仍无批次的账户数。不放进应用启动流程：滚动发布会重复执行。`PointBackfillSqlTest` 直接读清单里那段 SQL 在真实 MySQL 上验证「只补无批次账户、可重复执行、不碰已有批次」。

## 7. 对账扩展

`PointReconciler` 加第三条检查：批次剩余合计与余额不一致的账户。

```sql
SELECT p.point_code, p.count AS balance, COALESCE(SUM(l.remaining), 0) AS lot_total
FROM point_tbl p
LEFT JOIN point_lot l ON l.point_code = p.point_code
GROUP BY p.point_code, p.count
HAVING p.count <> COALESCE(SUM(l.remaining), 0)
LIMIT ?
```

复用现有指标与告警：多一条检查只是让 `athena_point_reconcile_last_mismatch` 更容易大于 0，不新增告警规则。错误日志里要区分「余额与流水不符」和「余额与批次不符」，否则排查时不知道先看哪张表。

### 调账与批次

批次不参与对外语义，但余额一变，批次必须跟着变，否则第三条检查立刻报警。已实现的对齐方式：

- `COMPENSATE`：加分按 ttl 建一个新批次（`point-adjust:<adjustNo>`），扣分走先到期先扣；
- `REPAIR`：余额按流水重算后，把批次合计对齐到重算结果——多出来的先到期先扣掉，不够的补一个永不过期批次（`point-repair:<adjustNo>`）。

已知缺口：`REPAIR` 只在余额确实被改动时对齐批次。如果余额本来等于流水合计、只是批次被人手工改乱，`REPAIR` 会返回 `applied=false`，此时差异留在对账里由人工处理。

另外，上线后尚未执行回填的存量账户（`point_lot` 里没有它的行）在扣减时按「无批次」处理：照常扣余额，只打 debug 日志。这类账户的批次差异由对账暴露，回填脚本执行后自愈。

## 8. 测试与验收

| 测试类 | 覆盖点 |
| --- | --- |
| `PointLotTest`（真实 MySQL） | 入账建批、`expire_at = now + ttl`、`ttl <= 0` 时 NULL、重复入账不重复建批 |
| `PointDeductLotTest` | 先到期先扣、永不过期最后扣、跨批扣减、余额不足时批次回滚、批次合计始终等于余额 |
| `PointExpireSchedulerTest` | 到期批次被清零并写 `point-expire:<id>` 负流水、余额同步减少、重复跑不重复冲减、余额不足时整批回滚并记 failed 指标、`batch-size` 截断、调度器启停 |
| `PointReconcilerTest`（扩展） | 第三条检查能发现「余额 300 但批次合计 200」 |
| 存量回填 | 脚本执行一次后 `SUM(remaining) = balance`，重复执行不新增行 |

验收标准：

1. 入账后 `point_flow`、`point_lot`、`point_tbl` 三者一致。
2. 扣减按到期时间升序消耗批次，永不过期批次最后动。
3. 过期任务跑一轮后，到期批次 `remaining = 0`、余额减少对应数量、流水多一条负值，且对账为 0。
4. 重复跑过期任务不重复冲减。
5. 全量 `mvn -B -Pexamples,extensions clean install` 通过。

## 9. 不做的事

- 不做「过期前提醒」：需要消息推送渠道，通知服务现在只打日志。
- 不做「过期积分找回/展期」：这是客服流程，接口上就是一笔 `COMPENSATE`，不需要专门能力。
- 不做多级过期策略（部分永久、部分按活动定制）：`expire_at` 已经能表达，先只按全局 ttl，活动级策略等有活动系统再说。
- 不做批次维度的查询接口：先保证账对，展示需求另开。
