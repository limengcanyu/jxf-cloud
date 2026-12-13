# 看板：告警回执

对应代码：`monitor/athena-alert-service` 的 `receipt` 包（`AlertReceiptMetrics`）。
看板：`deploy/monitoring/grafana/provisioning/dashboards/athena-runtime.json` 的「告警回执」一行。

## 1. 为什么加这一行

告警回执上线后，`athena_alert_pending` 这些指标只在 `/actuator/prometheus` 里躺着。
值班的人不可能为了看一眼「现在有几条没人接」去敲 `curl`；而没有这条曲线，
「15 分钟没人接」的告警响起来时，也说不清是**一直没人接**还是**刚响一下**。

四块面板分工很明确，按「现在 / 趋势 / 发生了什么 / 有没有人在动」排：

| # | 面板 | 查询 | 回答的问题 |
| --- | --- | --- | --- |
| 21 | stat「未确认告警（当前）」 | `sum(athena_alert_pending)` | 现在有几条在响、没人确认。绿 0 / 橙 ≥1 / 红 ≥5 |
| 22 | timeseries「未确认告警趋势」 | `athena_alert_pending` 按 `job` | 是哪一家没人接；是一直没回落，还是刚涨上来 |
| 23 | timeseries「告警事件（近 1 小时增量，按状态）」 | `sum by (status) (increase(athena_alert_event_total[1h]))` | 这一小时到底收到了什么：firing / resolved / skipped / failed |
| 24 | stat「确认次数（近 1 小时）」 | `sum(increase(athena_alert_ack_total[1h]))` | 有没有人在用确认动作，还是「处理了但不点」 |

第 23 块是这一行里信息量最大的：`failed` 持续出现说明回执表在丢行，这时**第 21 块会偏低**——
不是没人报警，是没记下来。两块放在一起看才能区分「风平浪静」和「仪表坏了」。

## 2. 取数与阈值

- `athena_alert_pending` 是 Gauge，抓取时查库（`AlertReceiptMetrics` 里查失败返 `NaN`）：
  库挂了这张图会断线，而不是画一条 0——断线在这里比 0 更接近事实。
- 第 21 块阈值用 `1` / `5`：`1` 是「确实有一条没人接」，`5` 已经超过「一个人同时处理得过来」的量，
  通常意味着没人值班或通知渠道断了。阈值只是颜色，真正的判定交给 `AthenaAlertUnacknowledged`（15 分钟）。
- 第 23、24 块用固定 `1h` 窗口而不是 `$__rate_interval`：这一行看的是「交接时这一小时发生过什么」，
  跟着缩放变窗口会让两个值班的人看到不同的数。

## 3. 布局

```
y=49  row  告警回执                                        (24×1)
y=50  stat 未确认告警（当前）        (0,8)   timeseries 未确认告警趋势 (8,16)
y=59  timeseries 告警事件（按状态）  (0,16)  stat 确认次数（近 1 小时）(16,8)
```

追加在「归档任务」之后，不动上面四行：`id` 从 20 起，`gridPos.y` 从 49 起，
与归档任务最后一行（y=40，高 9）不重叠。

## 4. 明确不做的

- 不做「告警事件明细表」面板：Grafana 的 table 面板查 Prometheus 只能拿到聚合值，明细在 `/alert/events`，
  点一下就有，放进看板反而要维护一个没人看的表。
- 不把 `athena_alert_event_total` 画成累计值：counter 重启会归零，累计线看起来像「告警突然消失」，
  一律用 `increase(…[1h])`。
- 不新增独立看板：这一行只有 4 块，单独一个 uid 要多维护一份 provisioning 和一份链接。

## 5. 验收

- `[monitoring]`：看板 JSON 合法、uid 不重复、四块面板里的 `athena_alert_*` 指标都能在 Java 指标常量里找到
  （`athena.alert.pending` / `athena.alert.event` / `athena.alert.ack`）；指标改名忘了改面板会直接 BUILD FAILURE。
- 真实 Grafana 11.6 加载 provisioning，`/api/dashboards/uid/athena-runtime` 取回 **24 个面板
  （17 个数据面板 + 7 个 row）**，新增四块 `id`（21–24）与 `gridPos` 在加载后无冲突。