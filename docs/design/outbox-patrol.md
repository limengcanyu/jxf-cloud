# outbox 补偿巡检（athena-component-reliable-message）

## 1. 问题

本地消息表已经把「业务写库」和「消息投递」绑在一起，但投递本身还是可能停住。现在能看见的只有两个数：

| 已有能力 | 看得见什么 | 看不见什么 |
| --- | --- | --- |
| `athena.outbox.pending` | 待投递**总数** | 这 100 条是刚写进去的，还是从上周挂到现在的 |
| `athena.outbox.dead` | 死信**总数** | 死信是刚出现的，还是三天前就该有人处理 |
| `POST /actuator/outbox` | 死信摘要 + 手动重投 | 要人主动打开，没人看就等于没有 |

典型的两种故障都逃得过这套观测：

1. **投递定时器没跑**。`dispatch-enabled=false` 配错服务、`SmartLifecycle` 启动失败、线程池被占满——消息一直躺在 `PENDING` 里，总数看着不高（业务本身量小），但每条都已经超期；
2. **僵死锁没被回收**。`SENDING` 的回收条件是 `updated_at <= now - lockTimeout`，如果库的时区/时钟和进程不一致，或者 `lockTimeout` 配得比事务还长，这些行会一直是 `SENDING`，既不重试也不死信，`pending` 和 `dead` 两个指标都不动。

**补偿巡检**就是补这一层：定期问一句「有没有哪条消息已经超过合理时间还没动」，把「滞留时长」变成指标。

## 2. 口径

| 决定 | 值 |
| --- | --- |
| 开关 | `athena.reliable-message.patrol.enabled`，**默认 true**（只读、一分钟一次 `GROUP BY`，代价可以忽略） |
| 扫描间隔 | `interval=1m` |
| `PENDING` 超期线 | `pending-stale=10m`，必须 **大于** `max-backoff`（默认 5m） |
| `SENDING` 超期线 | `sending-stale=5m`，必须 **大于** `lock-timeout`（默认 60s） |
| 指标 | `athena.outbox.stale{status=pending\|sending}`、`athena.outbox.dead.age`、`athena.outbox.patrol.failures`、`athena.outbox.patrol.duration`（最近一轮耗时，秒，见 [巡检耗时](outbox-patrol-duration.md)） |
| 数据动作 | **只读**。巡检不重投、不改状态、不删数据 |

**为什么只读**：重投是有副作用的运维动作，现在由 `POST /actuator/outbox` 由人决定。巡检如果把「看起来卡住」的消息自动拉回 `PENDING`，会把「MessageSender 配置错、永远发不出去」变成「每轮都重试一遍再死一次」，日志量翻倍而问题还在。巡检的职责是**叫醒人**，不是替人做决定。

## 3. 两条超期线为什么不能拍脑袋

`PENDING` 的行不是「一直没人管」就算异常：正常重试的流程是 `markRetry` → `PENDING` + `next_retry_at` 指数退避，最长退到 `max-backoff`（默认 5 分钟）。所以一条健康的 `PENDING` 最多 5 分钟没被动过。超期线定成 10 分钟才有意义——定成 1 分钟，每次重试都会被误报。

`sENDING` 同理：`claim` 抢到的行有 `lock-timeout`（默认 60s）的回收窗口，1 分钟内的 `SENDING` 完全正常。超期线 5 分钟，留 5 倍余量给「投递慢 + 数据库时间抖动」。

两条线都在**装配期**校验：`pending-stale <= max-backoff` 或 `sending-stale <= lock-timeout` 直接启动失败。这类配错的后果是「指标一直是红的」，人会很快学会忽略它——比没有指标更糟。

## 4. 流程

```
每 interval：
  now = Instant.now()
  stale = store.countStale(now - pendingStale, now - sendingStale)
       └─ SELECT status, COUNT(*) FROM athena_outbox_message
          WHERE (status='PENDING' AND updated_at < ?)
             OR (status='SENDING' AND updated_at < ?)
          GROUP BY status
  metrics.stale(PENDING) = stale[PENDING]
  metrics.stale(SENDING) = stale[SENDING]
  metrics.deadAge     = now - store.oldestDeadUpdatedAt()   （无死信时为 0）
  超过 0 就 WARN 一行，带条数和超期线，方便直接对着日志排
```

一次巡检是两条查询：一条 `GROUP BY status`（走 `idx_status_next_retry` 的前缀 `status`），一条 `MIN(updated_at)`（只扫 `FAILED` 那几行）。每分钟两次，不构成压力。

失败（表未建、数据库抖）只记日志 + `athena.outbox.patrol.failures` 计数，不抛出——和其它后台任务是同一套写法。

## 5. 指标与告警

| 指标 | 类型 | 含义 |
| --- | --- | --- |
| `athena.outbox.stale{status="pending"}` | Gauge | 超过 `pending-stale` 仍在等投递的条数 |
| `athena.outbox.stale{status="sending"}` | Gauge | 超过 `sending-stale` 仍被锁住的条数（僵死锁） |
| `athena.outbox.dead.age` | Gauge | 最老死信滞留秒数，没有死信为 0 |
| `athena.outbox.patrol.failures` | Counter | 巡检自己失败的轮数 |

`deploy/monitoring/prometheus/rules/athena-outbox-patrol.yml`：

- `AthenaOutboxStalePending`：`athena_outbox_stale{status="pending"} > 0` 持续 10m —— 持续两轮以上才报，避开「一次退避刚好跨过采样点」的噪声；
- `AthenaOutboxStaleSending`：`> 0` 持续 10m —— 僵死锁不会自己好，10 分钟足够确认；
- `AthenaOutboxDeadAged`：`athena_outbox_dead_age > 86400` 持续 1h —— 有死信超过一天没人处理，和已有 `AthenaOutboxDeadLetters`（30 分钟内有死信）互补：那条说「有死信」，这条说「没人管」；
- `AthenaOutboxPatrolFailing`：`increase(athena_outbox_patrol_failures_total[10m]) > 0` 持续 10m —— 巡检自己坏掉等于观测全瞎。

## 6. 表结构

不新建表，只读 `athena_outbox_message`（见 `docs/sql/reliable-message.sql`）。`updated_at` 在每次 `claim`、`markRetry`、`markSent`、`markDead` 时都会刷新，所以它能准确表示「最后一次有动作」的时间。

## 7. 测试

`OutboxPatrolTest`（真实 MySQL，复用 `MySqlOutboxSupport`）：

- 只有 `PENDING` 超过 10 分钟才算 stale：5 分钟前的不算（正常退避），15 分钟前的算；
- `SENDING` 超过 5 分钟算 stale；1 分钟前的不算（还在回收窗口里）；
- 死信滞留秒数取**最老**那条；没有死信时为 0；
- 巡检不改数据：跑完一轮后各行的 `status`/`updated_at` 与跑之前一致；
- 表不存在时 `inspectSafely` 不抛出，`failures` +1；
- 装配校验：`pending-stale <= max-backoff`、`sending-stale <= lock-timeout`、`interval <= 0` 一律拒绝构造。

## 8. 已知取舍

- **不区分 topic / 服务**。指标不带标签：`topic` 由业务命名，维度太散；要知道是哪类消息卡住，看 WARN 日志与 `POST /actuator/outbox` 的死信摘要。
- **不做自动重投**。理由见第 2 节。
- **`PENDING` 用 `updated_at` 而不是 `next_retry_at`**。`next_retry_at` 是「最早可再次投递」，一条 `next_retry_at` 在未来的行是正常的；`updated_at` 才是「最后有人碰它」的时间。
- **默认开**。它只读、代价小、能发现「指标全绿但消息不动」这类盲区；要关掉（例如只在部分服务上跑）改 `athena.reliable-message.patrol.enabled=false` 即可。