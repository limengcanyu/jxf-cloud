# outbox 管理端点补「下一轮执行时间」

## 1. 问题

`GET /actuator/outbox` 现在给出巡检与归档的上一轮读数（`patrol.stalePending`、`archive.rows` 等），但这些数字是**快照**，最多滞后一个 `interval`。运维看到 `stalePending=0` 时无法区分两种情况：

- 巡检刚跑过，确实一条都没滞留；
- 巡检压根没跑起来（`SmartLifecycle` 没启动、线程池被 `shutdownNow`、数据库连不上但失败计数还没人去查）。

以前只能靠"等一分钟再看一眼"来试。补上 `nextRunAt` 之后，问题从"上次是什么时候"变成"下次什么时候会更新"，一眼就能判断读数是不是新鲜的。

## 2. 口径

| 决定 | 值 |
| --- | --- |
| 字段 | `patrol.nextRunAt`、`archive.nextRunAt`，ISO-8601 `Instant` |
| 含义 | **预计**下一次执行时间 = 本轮结束时间 + `interval` |
| 从未执行 | 调度器 `start()` 时就写一次「启动时间 + interval」，所以启动后立刻有值 |
| 组件未装配 | 整个 `patrol` / `archive` 对象为 `null`（沿用现有语义，不新增哨兵值） |
| 任务已停止 | 保留最后一次写入的值，不主动清空 |

**为什么是"本轮结束 + interval"而不是精确的 `scheduleWithFixedDelay` 时刻**：`scheduleWithFixedDelay` 的下一轮时刻在上一轮结束之后才确定，Java 没有公开 API 能读出来。用「结束时间 + interval」是同一套规则的可复现值，误差为零（除了一轮内部极短的时间差）；如果一轮跑了 3 分钟而 interval 是 1 分钟，实际下一轮会立刻开始，此时 `nextRunAt` 会显示成过去时间——**"已经过期"本身就是要传达的信息**，说明这轮跑得比间隔还长，该调 interval 或查慢查询。

**为什么不做成 Prometheus 指标**：这是一个"给人排障时看一眼"的时间点，做成 gauge 还得处理时钟、时区与 staleness 语义，而现有 `athena.outbox.patrol.failures`、`athena.outbox.stale` 已经把"跑没跑""跑得怎样"表达清楚了。端点补时间点，指标保持原样。

## 3. 改动

- `OutboxPatrolMetrics`：加 `AtomicLong nextRunEpochMilli`（0 表示未写入），`void recordNextRunAt(Instant)`，`Snapshot` 末尾加 `Instant nextRunAt`（0 → `null`）。
- `OutboxArchiveMetrics`：同上，纯 JDK 实现，不动 `MeterBinder`。
- `OutboxPatrolScheduler` / `OutboxArchiveScheduler`：`start()` 里写一次「现在 + interval」；`inspectSafely()` / `archiveSafely()` 用 `finally` 在本轮结束后再写一次（成功、失败都要写，否则失败轮会让 `nextRunAt` 停在过去，看起来像任务死了）。
- `OutboxAdminEndpoint`：不用改结构，`Snapshot` 字段自动带出去。

## 4. 测试

- `OutboxPatrolTest` / `OutboxArchiveTest`：新建 metrics 时 `nextRunAt=null`；跑一轮后 `nextRunAt` 落在「现在 + interval」的合理区间内（给 5s 容差）；失败轮也写 `nextRunAt`。
- `OutboxAdminEndpointTest`：装配时的概览里 `patrol.nextRunAt` 有值、未装配时整个 `patrol` 仍为 `null`。
- `OutboxAdminHttpTest`：响应体里出现 `"nextRunAt":` 字段。

## 5. 取舍

- 不显示「上一轮持续多久」：需要改 `inspectOnce` 的返回签名，属于下一件事的范围；`nextRunAt` 已经能暴露「跑得比间隔长」。
- 不显示「本轮是成功还是失败」的布尔值：`failures` 是累计值，判断"是否在连续失败"要看增量，端点不适合做差分。
