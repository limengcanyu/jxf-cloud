# 冲突明细的归档：让这张表只留该留的

> 状态：设计（未开发）。业务侧第七件，`athena-point-service`。
> 上一件刚落地的 `point_idempotency_conflict` 只增不减，这一件给它补清理。

## 1. 问题

冲突明细是「低频但长期有用」的数据，两个方向都不能走极端：

- 不删：一次上游 bug 让某个键被死循环重试，一小时就能灌进几万行；表和查询都会慢慢变钝。
- 删太早：它是事后追溯的证据，「上周三那把 adjustNo 到底被谁换了账户」得翻得到。

所以和 `stock_deduct`、`order_request` 一样：**保留窗口 + 分批删除 + 可观测**，默认关闭，删数据的事必须显式打开。

## 2. 口径

| 项 | 取值 | 理由 |
| --- | --- | --- |
| 前缀 | `athena.point.conflict-archive.*` | 与 `athena.point.adjust`、`athena.point.lot` 等前缀并列，一看就知道属于哪块 |
| `enabled` | 默认 `false` | 会删数据 |
| `retention` | 默认 `90d`，下限 `7d` | 冲突是证据不是幂等键：比 `point_flow` 的 30 天归档更保守；下限 7 天，至少要盖住一个「改单 → 对账 → 复盘」的周期 |
| `interval` | 默认 `1h` | 低频数据，没必要更勤 |
| `batch-size` | 默认 `500` | `DELETE ... LIMIT`，不锁大范围行 |
| `max-batches` | 默认 `20` | 单轮最多 1 万行，积压分摊到多轮 |
| 管理端点 | `point-conflict-archive`，默认不装配 | 与前面两套归档端点同形：读快照 + `POST` 跑一轮，已有轮次在跑时 `skipped=true` |

## 3. 为什么按 `created_at` 删、还要补一个索引

`point_idempotency_conflict` 现有的两个索引是 `(kind, created_at)` 与 `(biz_key)`。
`(kind, created_at)` 服务不了「只按 `created_at` 扫窗口」——最左前缀是 `kind`，没有它就退化成全表扫。

所以表再加一个 `KEY idx_created (created_at)`，删除语句写成：

```sql
DELETE FROM point_idempotency_conflict WHERE created_at < ? ORDER BY id LIMIT ?
```

`ORDER BY id` 让每批按写入顺序从最老的开始删（`id` 自增，与时间同向），`LIMIT` 保证单语句不锁大范围。
这张表是本轮刚建的、还没上过线，直接改建表语句；已经建过的库补一条 `ALTER TABLE ... ADD KEY idx_created (created_at)`。

## 4. 指标

| 指标 | 类型 | 含义 |
| --- | --- | --- |
| `athena.point.conflict.archive{result=deleted}` | Counter | 累计删除行数 |
| `athena.point.conflict.archive{result=failed}` | Counter | 失败轮数（删不动也要看得见） |
| `athena.point.conflict.rows` | Gauge | 表当前行数，**每轮归档后采样一次**，不是每次抓取都 `COUNT(*)` |
| `athena.point.conflict.archive.duration` | Gauge | 最近一轮耗时（秒） |

行数仍然要暴露：删了多少是过程，表有多大是结果。行数只增不减，说明有人在死循环重试同一把钥匙——
那时候该看的是冲突本身，不是归档跑得够不够快。

## 5. 与上一件的关系

- 明细写入不受归档影响：归档只删 `created_at < cutoff` 的行，新冲突永远在窗口内；
- 归档删掉的行**不会**让幂等失效：幂等靠的是 `uk_deduct_no` / `uk_adjust_no` / `uk_message_id`，
  冲突表只是旁路证据。这一点与 `stock_deduct` 归档**相反**（那张表本身就是幂等键），
  所以这里的窗口可以更长、风险更低；
- 查询口的 `beforeId` 游标在归档后可能指向已被删的行：`id < beforeId` 仍然正确，只是那一页可能不满，
  调用方按 `hasMore` 判断即可。

## 6. 不做

- 不做「按 kind 分档保留」：`athena_outbox_message` 那样按主题分档是因为各 topic 的审计要求不同，
  这里三种 `kind` 的证据价值一样；
- 不做软删除/回收站：证据过期就是过期，留一列 `deleted_at` 只会让表和查询都变复杂；
- 不给归档加告警规则：与前面几套归档一致，看 `result=failed` 与 `duration` 即可；
- 不动写入路径与查询口的分页语义。

## 7. 验证计划

1. **归档执行**（`PointConflictArchiveTest`，真实 MySQL）：
   - 窗口内外的行混在一起 → 只删窗口外，窗口内一行不动；
   - `batch-size=2`、5 条过期行 → 一轮删 4 条（跑满 `max-batches=2`），第二轮删完剩 1 条；
   - 删不满一批提前结束（不会白跑满 `max-batches`）；
   - 行数 Gauge 跟着更新，`deleted` 计数累加。
2. **调度与护栏**（`PointConflictArchiveSchedulerTest`）：`retention` 短于 7 天抛 `IllegalArgumentException`、
   `interval <= 0` 抛；`runOnce` 连续两轮；持锁时再跑返回 `skipped=true`；失败轮记 `failed` 且执行时间照常刷新。
3. **端点**（`PointConflictArchiveEndpointTest`）：快照字段（保留窗口、累计删除、失败轮数、行数、下一轮时间）；
   触发返回本轮结果。默认不装配由配置类的 `@ConditionalOnProperty` 保证，不再重复测。
## 8. 已开发并测过

- 代码：`conflict` 包新增 `PointConflictArchiveProperties`（`athena.point.conflict-archive.*`）、
  `PointConflictArchiveMetrics`、`PointConflictArchiver`、`PointConflictArchiveScheduler`、
  `PointConflictArchiveEndpoint`、`PointConflictArchiveConfiguration`；`docs/sql/point.sql` 的建表语句补
  `KEY idx_created (created_at)`。
- 测试 11 条：`PointConflictArchiveTest`（3，真实 MySQL）、`PointConflictArchiveSchedulerTest`（5）、
  `PointConflictArchiveEndpointTest`（3）。point-service 模块从 136 条涨到 **147** 条。
- 变异两条都被抓住：① 单轮批数上限写成 `max-batches × 2` → 分批用例期望 4 实得 5；
  ② 行数在删除前采样 → 「只删窗口外」的行数断言期望 2 实得 5。
- 踩到的坑：验证「已有一轮在跑时跳过」时，测试若在同一线程里先 `lock()` 再调 `runOnce()`，
  `ReentrantLock` 可重入会让 `tryLock()` 成功，用例变成假绿——必须另起线程占锁。
  生产上调度线程与端点线程本就不同，不受影响。
