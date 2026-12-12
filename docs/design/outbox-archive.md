# outbox 表归档（reliable-message，`athena_outbox_message`）

## 1. 问题

[可靠消息组件](reliable-message.md) 的本地消息表只增不删：`save` 插一行，投递成功改 `SENT` 就再也不动了。下单日均 10 万条、每条订单一条 `order.created`，一年就是 3600 万行 `SENT`。

代价三块：

- 表空间和备份体积一直涨，`payload` 是 `LONGTEXT`，一条消息几十到几百字节，量级比纯计数表更实；
- 投递路径的 `claim` 走 `idx_status_next_retry`，`SENT` 行虽然不满足 `status = 'PENDING'`，但索引里照样存在，B+ 树层级和扫描代价随之变高；
- [outbox 补偿巡检](outbox-patrol.md) 的 `MIN(updated_at)` 与 `GROUP BY status` 查询面变大。

`SENT` 行唯一的价值是「这条消息确实投出去过」的凭证，只需要覆盖排查问题的时间窗，两年前的那条 `SENT` 不会有人再看。所以需要一个后台任务按保留窗口删掉它们。

## 2. 口径

| 决定 | 值 |
| --- | --- |
| 开关 | `athena.reliable-message.outbox-archive.enabled`，**默认 false**，k8s 里显式打开 |
| 保留窗口 | `retention=30d`（下限 1 天） |
| 跑批间隔 | `interval=1h` |
| 单批 / 单轮 | `batch-limit=1000`、`max-batches=20`，单轮最多删 2 万行 |
| 删除条件 | `status = 'SENT' AND updated_at < cutoff` |
| 指标 | `athena.outbox.archive{result=deleted\|failed}`、`athena.outbox.rows` |
| 告警 | 归档失败 1h 内 > 0 持续 10m；表行数 > 200 万持续 6h |

**为什么默认关闭**：这是删除操作，删了什么就没了。虽然删的只是 `SENT` 行，但「保留多久的投递凭证」是运维口径，不能由组件的默认值替部署方决定。

**为什么保留窗口下限是 1 天**：一天以内基本可以断定是配置写错（`30d` 写成 `30m`）。校验放在装配期，配错直接启动失败，比让它把当天的投递记录全删掉安全。

## 3. 为什么只删 `SENT`

四种状态里只有 `SENT` 是终态且已无用途：

| 状态 | 能否删 | 理由 |
| --- | --- | --- |
| `PENDING` | 不能 | 还没投出去，删了就是丢消息 |
| `SENDING` | 不能 | 正在别的实例手里，或者已经僵死；僵死要让 [巡检](outbox-patrol.md) 看见并回收 |
| `SENT` | 可以 | 已投递，只剩凭证价值 |
| `FAILED` | **不能** | 死信是要人工看的数据。删了就再也查不出「哪条消息在什么时候因为什么失败」——这正是死信存在的意义 |

`FAILED` 的清理必须走人工：排查完、从 `/actuator/outbox` 重投或确认放弃，由人决定。归档只清已完成的，不碰待处理的。这和 [下单幂等表归档](order-request-archive.md) 里「`order_id IS NULL` 的老行不删」是同一条原则：**归档只删已经走完流程的行**。

## 4. 用 `updated_at` 而不是 `created_at`

`created_at` 是入队时间，`updated_at` 是最后一次状态变更时间（投递成功那一刻）。一条消息可能退避重试了 3 天，`created_at` 很老、`SENT` 是刚才——按 `created_at` 删，会在它刚投递成功时立刻删掉凭证，等于没有保留窗口；按 `updated_at` 算，窗口才是真正的「投递成功后保留 30 天」。

`markSent` 一定会把 `updated_at` 刷新（见 `JdbcOutboxStore#markSent`），所以 `SENT` 行的 `updated_at` 就是投递完成时间。

## 5. 流程

```
每 interval:
  cutoff = now - retention
  for round in 1..maxBatches:
      n = DELETE FROM athena_outbox_message
          WHERE status = 'SENT' AND updated_at < cutoff LIMIT batchLimit
      total += n
      if n < batchLimit: break          # 窗口外已清完，不用跑满
  metrics.deleted += total
  metrics.rows = COUNT(*)              # 每轮采样一次
```

删不满一批就提前结束：说明窗口外已经清空，继续跑只是空转 19 次 `DELETE`。单轮上限 2 万行是为了让积压分摊到多轮消化，而不是一次性长事务把从库延迟和 binlog 一起推高——和 [消费去重表归档](reliable-message.md#7-消费去重表归档)、[幂等表归档](stock-deduct-archive.md) 同一套写法。

失败（表未建、数据库抖、从库只读）只记日志并给 `result=failed` 计数，不抛出：一次抖动不能把定时任务打死。`point` 服务只消费不发消息、也没建 outbox 表，如果误开了开关，表现就是每轮一条 WARN，不会影响服务。

## 6. 表结构与索引

不新建表，只给 `athena_outbox_message` 补一个索引：

```sql
KEY idx_status_updated (status, updated_at)
```

**为什么必须补**：已有的 `idx_status_next_retry (status, next_retry_at)` 只能定位到 `status = 'SENT'` 这个前缀，没法按 `updated_at` 过滤。随着 `SENT` 行占全表 90% 以上，每删一批都要把全部 `SENT` 行扫一遍、逐行判断 `updated_at`，`LIMIT` 反而成了摆设——批次越小、扫得越勤。有 `(status, updated_at)` 之后，`DELETE ... WHERE status='SENT' AND updated_at < cutoff LIMIT n` 只需范围扫描过期的那一段，成本与「实际删掉的行数」同阶。

代价是每次插入多维护一个二级索引、每次 `markSent` 改 `updated_at` 时多一次索引更新。相对于投递路径每秒几条的写入量，这个代价可以接受；反过来，缺了它归档会随表增长越来越慢，最后回到「不删」的状态。

历史库补索引走 `ALTER TABLE athena_outbox_message ADD KEY idx_status_updated (status, updated_at)`，MySQL 8 默认 `ALGORITHM=INPLACE`，可在业务运行中做，但仍建议低峰执行并观察一次。

## 7. 配置

```yaml
athena:
  reliable-message:
    outbox-archive:
      enabled: false          # 生产显式打开
      retention: 30d
      interval: 1h
      batch-limit: 1000
      max-batches: 20
```

k8s 里只在 `athena-order` 容器加一条环境变量，**不进共享 ConfigMap**：

```yaml
env:
  - name: ATHENA_RELIABLE_MESSAGE_OUTBOX_ARCHIVE_ENABLED
    value: "true"
```

为什么只在 order：只有 order 会写 outbox（`order.created`）。`point` 服务把 `dispatch-enabled` 置成了 false，不产出消息，表是空的，开了也只是每小时空跑一次 `DELETE`。多实例部署时不需要只开一个副本——`DELETE ... LIMIT` 本身幂等，两个实例同时跑也只是有一方删到 0 行。

## 8. 指标与告警

| 指标 | 类型 | 含义 |
| --- | --- | --- |
| `athena.outbox.archive{result="deleted"}` | Counter | 累计删除行数 |
| `athena.outbox.archive{result="failed"}` | Counter | 失败轮数（失败也计数，否则「删不动」在监控上看不出来） |
| `athena.outbox.rows` | Gauge | 表当前行数，每轮采样一次 |

行数不进 Gauge 的 supplier：`COUNT(*)` 要扫索引，放进 supplier 等于每次抓取都算一遍。一轮采样一次足够看趋势。

`deploy/monitoring/prometheus/rules/athena-outbox-archive.yml`：

- `AthenaOutboxArchiveFailed`：`increase(athena_outbox_archive_total{result="failed"}[1h]) > 0` 持续 10m；
- `AthenaOutboxTableGrowing`：`athena_outbox_rows > 2000000` 持续 6h。行数只增不减通常不是「消息变多」，而是保留窗口配得太长或归档没跑，阈值按真实日发送量 × 保留窗口再留一倍余量调，不要照抄 200 万。

## 9. 测试

`OutboxArchiveTest`（真实 MySQL，复用 `MySqlOutboxSupport` 与 `docs/sql/reliable-message.sql`，不起 Spring 上下文）：

- 只删窗口外的 `SENT`：40 天前删，10 天前保留，正好等于 cutoff 的保留（严格小于）；
- `PENDING`/`SENDING`/`FAILED` 的老行一条都不删——这是本组件和幂等表归档的关键差异；
- 分批：`batch-limit=2`、`max-batches=3`，7 条过期一轮删 6 条，下一次调用删掉最后 1 条；
- 窗口外没行时返回 0，且不误删；
- 指标：`deleted` 累计、`rows` 每轮采样、失败轮数单独计；
- 表不存在时 scheduler 只记日志、`failed` +1，不抛出；
- scheduler 跑一轮就是按 `retention` 算 cutoff（31 天前没了、29 天前还在）；
- 配置校验：`batch-limit<=0`、`max-batches<=0`、`retention<1d`、`interval<=0`、表名非法一律拒绝构造；
- `MeterBinder` 绑定后指标名与取值正确；
- 装配：默认不装配，显式打开后 bean 与配置项绑定正确。

## 10. 已知取舍

- **删早了只能靠备份找凭证**。保留窗口要覆盖「排查一次投递问题最长需要多久」，30 天是安全余量；短于 7 天基本没有运维价值（线上问题往往要一周后才回溯）。
- **归档不补历史**。打开开关后从当前时间往前算窗口，历史 `SENT` 按 30 天窗口逐轮消化，不会第一次就把几千万行一次删掉。
- **不归档 `FAILED`**。死信清理留给人工，理由见第 3 节。
- **`COUNT(*)` 每轮一次**。表被归档压在「日发送量 × 30 天」量级时（10 万/日约 300 万行）一次全索引扫描是秒级，可以接受；如果行数突破千万，应该改成读 `information_schema.TABLES` 的估算值，而不是加索引。
- **删除与投递不冲突**。`claim` 只碰 `PENDING`/`SENDING`，归档只删 `SENT`，条件互斥；两者挨在一起跑也不会互相加锁等待，除了共享同一张表的元数据锁（毫秒级）。