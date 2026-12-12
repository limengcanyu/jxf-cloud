# 巡检单轮耗时与「跑得比间隔长」告警

## 1. 问题

`nextRunAt`（见 [下一轮执行时间](outbox-admin-next-run.md)）能让人在端点上看出来「这轮超出了间隔」，但要有人主动去看。巡检本身在扫 outbox 表：

- 表变大、`idx_status_updated` 被误删、库在打满 IO，都会让单轮扫描从毫秒级滑到秒级；
- 一旦单轮耗时超过 `interval`，`scheduleWithFixedDelay` 会立刻接着跑下一轮，**任务变成不间断扫描**，把数据库压得更狠，形成正反馈。

这条链路不会立刻让 `stalePending` 涨（扫描还在做），所以现有三条告警都报不出来。需要一个能直接表达「巡检变慢了」的指标。

## 2. 口径

| 决定 | 值 |
| --- | --- |
| 指标 | `athena.outbox.patrol.duration`（Gauge，**秒**，Micrometer 基单位） |
| 含义 | 最近一轮 `inspectOnce()` 的墙钟耗时，成功与失败轮都记 |
| 端点字段 | `patrol.lastRunMillis`（毫秒，和网关的 `timeoutMillis` 口径一致） |
| 从未执行 | 指标为 0、端点字段为 0（不是 `null`：`0` 表达"没有耗时数据"，且不会让 Gauge 缺样本） |
| 告警阈值 | `> 30` 秒持续 10 分钟（默认 `interval=1m` 的一半） |

**为什么记秒而不是毫秒**：Micrometer 约定 `duration` 类指标用秒，Prometheus 侧会变成 `athena_outbox_patrol_duration_seconds`，和 `http_server_requests_seconds` 这套习惯一致。端点仍给毫秒，因为运维看的是"这轮 300ms"还是"这轮 3s"，毫秒更直观。

**为什么阈值取 interval 的一半而不是"大于 interval"**：等到超过 interval 才报，意味着一轮已经在拖住下一轮了。取一半是提前量：单轮 30 秒对一张几十万行的表已经不正常（有索引时应该是个位数毫秒）。**改了 `interval` 就要同步改这条规则**，这条写进告警的 description 里，避免以后有人把 interval 调到 5 分钟还以为规则还准。

**为什么只做巡检、不做归档**：归档有 `LIMIT` + `max-batches` 双重上限，单轮耗时天然有界；巡检是三条 `COUNT`/`MIN` 聚合，受数据量和索引影响更大。归档变慢会先体现为 `athena.outbox.rows` 不降，已有观测面。

## 3. 改动

- `OutboxPatrolMetrics`：加 `AtomicLong lastRunMillis`、`void recordRunMillis(long)`；`athena.outbox.patrol.duration` 用 `Gauge.builder(name, lastRunMillis, v -> v.get() / 1000.0)`；`Snapshot` 在 `failures` 之后加 `lastRunMillis`。
- `OutboxPatrolScheduler#inspectSafely`：`System.nanoTime()` 打点，`finally` 里算毫秒后 `recordRunMillis`，再接原来的 `recordNextRunAt`。用 `nanoTime` 而不是 `currentTimeMillis`：后者会被 NTP 校时拉回去，算出负数。
- 告警 `athena-outbox-patrol.yml` 加 `AthenaOutboxPatrolSlow`。

## 4. 测试

- `OutboxPatrolTest`：跑一轮后 `lastRunMillis >= 0` 且与 `duration` Gauge 一致（秒 = 毫秒/1000）；用动态代理包一层「每次调用睡 300ms」的 `OutboxStore`，断言 `lastRunMillis >= 250`——证明这个数是真测出来的，不是写死的 0。
- 失败轮也记耗时：`schedulerToleratesMissingTable` 里补断言。
- `OutboxAdminEndpointTest`：`Snapshot` 构造参数同步。

## 5. 取舍

- 不记「最近 N 轮的平均/最大值」：需要环形缓冲，而告警用「最近一轮」已经够——单轮突然变慢和持续变慢都会命中 `> 30s for 10m`。
- 不把耗时做成 Timer（含分位数）：一轮一个样本，Timer 的百分位没有意义。
- `duration` 不进 `Snapshot` 的秒字段，避免端点上出现两个单位。
