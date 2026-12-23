# 告警事件也要留个期限

> 状态：已开发并测过（第 9 节）。`athena-alert-service` 第十六件，接在[按严重度过滤出站](alert-notify-severity-filter.md)之后。

## 1. 问题

`alert_event` 是「每次 webhook、每条 alert 一行」，`alert_ack` 是「每个 fingerprint 最近一次确认」。
两张表都只增不减：规则有 40 条，一天几十次触发，一年就是几万到几十万行。

真正被拖慢的不是查历史（那本来就少），而是**每次 Prometheus 抓取都要跑一次的 Gauge**：
`athena_alert_pending` 走 `countPending()`，`athena_alert_notify_retry_*` 走 `countByStatus()`。
前者扫 `alert_event`，表越大越慢，抓取超时会让整个 `/actuator/prometheus` 变慢。

死信表已经有 30 天窗口（[死信清理](alert-notify-retry-archive.md)），事件表还没有。

## 2. 只删「已恢复且够老」，FIRING 永不删

| 行 | 处理 |
| --- | --- |
| `status='RESOLVED'` 且 `received_at < now - retention` | 分批删 |
| 其余（含所有 `FIRING`） | **永不删** |

`FIRING` 不是历史，是「现在还在响」的事实：`/alert/pending`、`AthenaAlertUnacknowledged`、
以及「响了之后恢复要推第二条」的判断都靠它。删掉会直接让告警系统失去记忆。

恢复时间用 `received_at`（RESOLVED 那次 webhook 的接收时间），不用 `ends_at`：
后者来自 Alertmanager 的 `endsAt`，可能为空（我们自己的规则不一定填），`received_at` 一定有。

## 3. 确认记录跟着事件走

`alert_ack` 一个 fingerprint 只有一行。事件删干净之后这行就成了孤儿——它对应不上任何一次触发，
`/alert/pending` 也不会再用到它。

清理顺序：**先删事件，再删孤儿 ack**。

```sql
-- 1) 分批删超期已恢复的事件
DELETE FROM alert_event
WHERE status = 'RESOLVED' AND received_at < ?
ORDER BY id LIMIT <batch-size>;

-- 2) 删孤儿 ack（该 fingerprint 已经没有任何事件，且 ack 本身也过了窗口）
DELETE a FROM alert_ack a
LEFT JOIN (SELECT DISTINCT fingerprint FROM alert_event) e ON e.fingerprint = a.fingerprint
WHERE e.fingerprint IS NULL AND a.ack_at < ?;
```

第 2 步也看 `ack_at < cutoff`：万一有「刚确认、事件刚被别的东西删掉」的竞态，别把人刚点的确认抹掉。
`ack_ack` 没有 `id` 列，不能按 id 分批，但它是每 fingerprint 一行、量比事件小一个数量级，一条 DELETE 足够。

## 4. 窗口与调度

```yaml
athena:
  alert:
    retention:
      enabled: true
      days: 180          # 下限 30
      interval: 24h
      batch-size: 500
      max-batches: 20    # 一轮最多 1 万行
```

- 180 天：告警事件的用途是「复盘、交接、追责」，半年足够；再多就是纯历史包袱。
- 24 小时一轮：这件事不急，一天一次足够，也不需要跟重投（15s）/死信清理（1h）挤在一起。
- 下限 30 天：比这更短基本是配错。

## 5. 两个端点

- `GET /alert/events/retention`：**预演**。给 `days`、`cutoff`、`deletable`（超期已恢复条数）、
  `orphanAcks`（可删的确认条数）、`firing`（永远不会被删的条数，用来让人放心）、`nextRunAt`、`lastPurged`。
- `POST /alert/events/purge`：立即跑一轮，返回 `{deletedEvents, deletedAcks, cutoff, durationMillis}`。

不做 `confirm=true` 两段式（`release_record` 是那么做的）：那边是**无人值守也会删**的敏感记录，
这里删的是「已恢复且半年前」，定时器本来就会删——要保护就保护窗口，而不是多按一次确认。

## 6. 指标

- `athena.alert.event.purged`（counter，本轮删掉的事件条数）
- `athena.alert.event.retention.failed`（counter，整轮失败）

`firing` 那个数不单独做指标：`athena_alert_pending` 已经是「还在响且没人确认」的口径，
再开一个容易让人对着两条曲线猜。

## 7. 不做

- 不删 `FIRING`，任何情况下都不删；
- 不归档到冷表：半年前的告警事件没有「以后还要查」的场景，留文本反而让人以为有据可查；
- 不清理 `release_record`：它有自己的 [`/release/retention`](release-retention.md)；
- 不按 alertname / application 分档：量级还没到需要分档的程度，先一刀切；
- 不做「删前导出」。

## 8. 验证计划

真库（`AlertEventRetentionIntegrationTest`，Testcontainers MySQL）：

| 用例 | 钉住什么 |
| --- | --- |
| 超期 `RESOLVED` 被删 | 基本路径，返回条数 |
| 未超期 `RESOLVED` 留着 | 窗口边界 |
| `FIRING` 再老也不删 | **最关键**：删了等于告警系统失忆 |
| 孤儿 ack 被删、有事件的 ack 留着 | 确认记录跟着事件走 |
| 一轮只删 `max-batches*batch-size` | 分批上限 |

单测（`AlertEventRetentionSchedulerTest`）：`enabled=false` 一轮不做；撞锁跳过；整轮异常不打死且 `nextRunAt` 往后排。

变异：删条件去掉 `status='RESOLVED'` → 「`FIRING` 再老也不删」红；孤儿 ack 的 `LEFT JOIN` 条件反了（`IS NOT NULL`）
→ 「有事件的 ack 留着」红。

## 9. 已开发记录

- **改了哪些文件**：新增 `AlertEventRetentionProperties`（`athena.alert.retention`：enabled / days / interval /
  batch-size / max-batches）、`AlertEventRetentionService`（`preview` 只数、`purgeOnce` 先删事件再删孤儿 ack）、
  `AlertEventRetentionScheduler`（`SmartLifecycle` + 独立线程 `athena-alert-event-retention`）、
  `AlertEventRetentionController`（两个端点）、`AlertEventRetentionConfiguration`（手工 `@Bean` 装配）；
  `AlertReceiptMetrics` 加 `eventPurged(int)` / `eventRetentionFailed()`；`application.yml` 补 `retention` 段。
- **测试**：真库 7 例 + 单测 4 例，alert-service 269 全绿（单测 177 / IT 92）。
- **两条变异都被抓住**：删条件去掉 `status='RESOLVED'` → 「`FIRING` 再老也不删」红（`expected: <1> but was: <2>`）；
  孤儿 ack 的 `LEFT JOIN` 从 `IS NULL` 改成 `IS NOT NULL` → 「孤儿删、有事件的留」红（`expected: <1> but was: <0>`）。
- **踩到的坑**：撞锁那条用例一开始把 `inFlight` 断言写在 `finally` 释放锁之后，锁已经放掉必然 `false`；
  断言要放在 `runOnce()` 之后、`release.countDown()` 之前。
- **没有另开告警规则**：`purged` 是「做了多少事」不是「出事了」，失败也只在下一轮重试，
  真正的症状会体现在 `athena_alert_pending` 与表体积上；等真出现过「一轮一直失败」再加规则，不预置。
