# 积分余额与流水对账（point-service）

## 1. 目标

积分现在有两份数据描述同一笔钱：

- `point_tbl.count` —— 当前余额，由 `creditOnce` 用 upsert 增量维护；
- `point_flow` —— 明细流水，每笔入账一行。

按设计，任一账户都应满足 `balance = SUM(flow.count)`。但「按设计」不等于「实际」：并发 upsert、人工改库、将来的扣减接口、异常回滚，都可能让两者分叉，而分叉之后没有任何地方会发现——用户看到的余额和明细对不上时，问题已经上线很久了。

这一件补一个**只读**的对账任务：定时比对两者，发现不一致就记 ERROR 日志并打指标，交给告警。

## 2. 为什么不能自动修复

对账发现不一致时最诱人的做法是「以流水为准重算余额」。不做，原因：

- 不知道该信谁。流水缺失（比如入账时事务异常但余额已加）和余额被人工改动，都表现为同一个「不一致」，自动重算会把人工调账直接抹掉。
- 修复动作本身需要幂等与审计。自动 UPDATE 余额没有留痕，出问题时无法回答「谁在什么时候改了这笔钱」。

所以这一件只**报告**：`pointCode`、`balance`、`flowTotal`、`diff` 四个字段写进日志，人来判断。修复是下一件事（带操作人、带审计表）。

## 3. 两条检查

### 3.1 余额与流水不一致

```sql
SELECT p.point_code, p.count AS balance, COALESCE(SUM(f.count), 0) AS flow_total
FROM point_tbl p
LEFT JOIN point_flow f ON f.point_code = p.point_code
GROUP BY p.point_code, p.count
HAVING p.count <> COALESCE(SUM(f.count), 0)
LIMIT ?
```

一条 SQL 拿全，而不是「先查所有账户再逐个 SUM」——后者是典型的 N+1，账户上万时每天扫一遍就是上万次往返。

### 3.2 有流水但没有账户行

`point_tbl` 是主表，上面的 LEFT JOIN 从它出发，天生看不到「流水存在但账户行不见了」这种更严重的情况（通常意味着有人手工删了账户行）。单独一条：

```sql
SELECT f.point_code, 0 AS balance, SUM(f.count) AS flow_total
FROM point_flow f
LEFT JOIN point_tbl p ON p.point_code = f.point_code
WHERE p.id IS NULL
GROUP BY f.point_code
LIMIT ?
```

`balance` 固定 0，`diff` 因此是负的流水总额，含义是「这个账户的余额整个丢了」。

## 4. 指标与告警

| 指标 | 类型 | 标签 | 说明 |
| --- | --- | --- | --- |
| `athena.point.reconcile.mismatch` | Counter | 无 | 累计发现的不一致条数 |
| `athena.point.reconcile.last.mismatch` | Gauge | 无 | 最近一轮的不一致条数 |

Gauge 用来看「现在是否还有问题」，Counter 用来看「问题出现得多频繁」。两者都不带 `pointCode` 标签——账户 id 的基数不可控，打标签会把 Prometheus 打爆。具体账户只出现在日志里。

告警 `deploy/monitoring/prometheus/rules/athena-point-reconcile.yml`：

- `AthenaPointBalanceMismatch`：`athena_point_reconcile_last_mismatch > 0`，持续 10 分钟，`critical`。阈值只能是 0：账不平没有「轻微」这一说。

## 5. 调度

和消费去重表归档同一套写法：`SmartLifecycle` + 单线程 `ScheduledExecutorService`，不依赖 `@EnableScheduling`，单轮异常只记日志、不让线程死掉。

| 配置 | 默认 | 说明 |
| --- | --- | --- |
| `athena.point.reconcile.enabled` | `false` | 默认关闭：对账是全表扫描，不该在每个开发环境里跑 |
| `athena.point.reconcile.interval` | `24h` | 扫描间隔 |
| `athena.point.reconcile.max-mismatch` | `20` | 单次查询最多返回多少条不一致，防止一次日志刷屏；超出的部分下一轮还能再查出来 |

多实例部署时每个实例都会跑同一份只读查询：结果正确，只是日志重复。不值得为此加分布式锁，真要收敛就上 `ShedLock` 那一层，属于独立话题。

## 6. 测试与验收

| 测试类 | 覆盖点 |
| --- | --- |
| `PointReconcilerTest` | 真实 MySQL：正常账户不报；把余额改大、改小都能查出且 `diff` 正负正确；孤儿流水（有流水无账户行）单列一类；`max-mismatch` 截断生效；指标 Counter 累加、Gauge 反映最近一轮 |
| `PointReconcileConfigurationTest` | 不开 `enabled` 时上下文里没有 scheduler；开了才有，且关闭上下文会停线程 |

验收标准：

1. 正常账户零误报——对账任务本身制造噪音等于没有。
2. 余额偏大、偏小、孤儿流水三种情况都能定位到 `pointCode` 与差额。
3. 全量 `mvn -B -Pexamples,extensions clean install` 通过。

## 7. 不做的事

- 不自动修复余额（见第 2 节）。
- 不做按时间段抽样的「轻量对账」：全表扫描在一天一次的量级下可以接受，先要正确性。
- 不加分布式锁（见第 5 节）。
- 不把对账结果落表：现在只需要「有没有问题」和「哪几个账户」，日志 + 指标够用；要做趋势再落表。
