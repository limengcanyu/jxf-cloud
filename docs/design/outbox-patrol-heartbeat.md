# outbox 巡检心跳：从「上一轮怎么样」到「还在不在跑」

## 1. 问题

巡检这块现有的四个指标里，三个是「最近一次读数」的 Gauge：
`athena.outbox.stale{status}`、`athena.outbox.dead.age`、`athena.outbox.patrol.duration`。
它们有个共同的盲区——**巡检停摆时全部冻在最后一轮的值上**。

停摆的几种常见形态：

- `patrol.enabled=false` 被误改，Bean 压根没注册；
- `SmartLifecycle` 没启动（早期 `bootstrap` 顺序问题踩过）；
- 线程被外部中断后没恢复（`stop()` 后没再 `start()`）；
- 单实例部署时副本被缩容，剩下的是没跑定时任务的实例。

停摆当时如果表是干净的（`stale=0`、`dead.age=0`、耗时 20ms），看板一片绿，
`AthenaOutboxStalePending` 这类「> 0 才报」的告警也不会响——**坏就坏在什么都没发生**。
已有四条告警都建立在「有数字变化」上，唯独没有一条在问「数字还动吗」。

## 2. 口径

| 决定 | 值 |
| --- | --- |
| 指标 | `athena.outbox.patrol.runs`（Counter，每跑完一轮 +1） |
| 成功/失败轮 | 都 +1。失败轮证明调度器活着，那类问题由 `failures` 单独表达 |
| Prometheus 侧 | `athena_outbox_patrol_runs_total` |
| 告警 | `AthenaOutboxPatrolStalled`：`sum(increase(athena_outbox_patrol_runs_total[5m])) == 0`，`for: 5m`，`severity: warning` |

**为什么用计数器而不是「最近一轮时间戳」Gauge**：时间戳要拿 `time()` 去减，依赖 Pod 与 Prometheus
的时钟一致；跨节点几十秒偏差很常见，阈值因此不敢定紧。计数器只做「有没有增加」，除了「重启后归零」
（`increase` 自动处理重置）不受时钟影响，还能用 `sum` 天然聚合多副本。

**为什么窗口 5 分钟 + `for: 5m`**：默认 `interval=1m`，5 分钟窗口足以覆盖一次抖动、一次滚动发布
（新 Pod 起来第一个轮次要等一个 interval）。`for: 5m` 再叠一层，等于「连续 10 分钟零轮次」才报，
避免每次重启都叫人。改 `interval` 要同步改窗口，这一点写进告警 description。

**为什么不用 `or vector(0)`**：`sum(increase(...))` 在指标完全不存在时返回空，告警静默。
看起来是漏洞，其实是故意的——指标不存在说明这个服务没启用可靠消息组件（网关、alert 就没有），
或者抓取本身坏了。前者不该报，后者属于抓取层问题（`up` / scrape 失败），不该由业务告警兜。
如果在这里加 `or vector(0)`，每个没接可靠消息的服务都会常亮一条「巡检停摆」。

## 3. 改动

- `OutboxPatrolMetrics`：加 `RUNS_METRIC`、`AtomicLong runs`、`FunctionCounter` 注册、`recordRun()`；
  与 `failures` 一样用 `FunctionCounter`，Micrometer 导出成 `_total`。
- `OutboxPatrolScheduler#inspectSafely`：`finally` 里 `recordRunMillis` 之后调 `recordRun()`。
  放在 `finally` 而不是 `try` 末尾：失败轮也要有心跳，否则「一直失败」会被误判成「停摆」，
  两类故障的处置完全不同（失败看日志，停摆看调度器）。
- 看板：原来「下游与消息」行里一条「outbox 巡检耗时」时序图升级成独立的「outbox 巡检」行：
  - stat「最近一轮耗时」：`max(athena_outbox_patrol_duration_seconds)`，30s 橙 / 60s 红；
  - stat「近 5 分钟轮数」：`sum(increase(athena_outbox_patrol_runs_total[5m]))`，为 0 变红；
  - 时序「巡检速率」：`sum(rate(athena_outbox_patrol_runs_total[5m])) * 60`，即「轮/分」，正常应为 1；
  - 时序「巡检耗时趋势」：保留原来那条曲线。

## 4. 测试

- `OutboxPatrolTest`：跑一轮后 `runs()==1` 且 `athena_outbox_patrol_runs_total` 计数为 1；
  失败轮同样 +1（`schedulerToleratesMissingTable` 里补断言），证明心跳与成功失败解耦。
- `promtool test rules`：`outbox-patrol-stalled.test.yml` 两段——轮数不涨时告警触发、轮数正常增长时不触发。
- `verify.sh` 的 `[prometheus]`、`[monitoring]` 两段会带上新规则与新面板。

## 5. 取舍

- **不做「巡检耗时」的 P99**：巡检是单线程定时任务，没有多请求可聚合，最后一行耗时就是全部事实。
- **不把 `nextRunAt` 做成指标**：它已经在 `/actuator/outbox` 上，且是「计划值」不是「事实值」；
  拿计划值做告警，等于相信调度器的承诺。
- **归档任务不做心跳**：归档默认关闭、失败已有 `athena.outbox.archive.failures`，且它不参与消息可达性；
  巡检停摆会直接导致消息积压，优先级不同。