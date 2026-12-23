# 通知重投自己也要报警：卡住与死信

> 状态：已开发并测过（第 7 节）。`athena-alert-service` 第十四件，接在[死信清理](alert-notify-retry-archive.md)之后。

## 1. 问题

重投队列已经有列表、summary、replay、purge 四个读口，但那是「有人去看才有用」的东西。
值班不会每分钟刷 `/alert/notify/retries/summary`，于是两种真问题会被静默吃掉：

- **通知卡住**：对端 webhook 挂了，队列里攒了几十条 `PENDING`，重投一直在试、一直失败。
  这期间所有告警只在 alert-service 内部记账，群里一条都没收到——比没有告警系统更危险，
  因为大家以为「没消息就是没问题」。
- **通知彻底没送达**：重投到上限转 `DEAD`。这条告警永远不会到群里，而它可能正是「订单服务 5xx」这种。

上一件定了「死信要人看，不该被一条曲线糊过去」。这条立场不变——`summary` 与列表仍是读口，
但**要让「需要人看」这件事自己发出声音**：加一条告警规则去读那两个数。

## 2. 指标

| 指标 | 类型 | 来源 |
| --- | --- | --- |
| `athena.alert.notify.retry.pending` | Gauge | 已有。抓取时 `GROUP BY status` 取 `PENDING` |
| `athena.alert.notify.retry.dead` | Gauge | **新增**。同一个 `GROUP BY` 取 `DEAD` |
| `athena.alert.notify.retry.archive.failed` | Counter | 死信清理整轮失败，上一件已有 |

`dead` 之所以这次要进指标：告警规则只能基于 Prometheus 能抓到的东西，
端点里的数再准也进不了规则。它不是「面板上的一条曲线」，而是「叫人的那个信号」；
`summary` 仍然是排查时的第一眼。

两个 Gauge 查库失败都返回 `NaN`：规则不触发，宁可「暂时没有值」，也不要因为查库失败误报一通。

## 3. 三条规则

都放进 `deploy/monitoring/prometheus/rules/athena-alert-receipt.yml`——那个文件的主题就是
「告警系统自己有没有坏」，重投与死信属于同一件事，不另开文件。

| 告警 | 表达式 | `for` | 严重度 | 在说什么 |
| --- | --- | --- | --- | --- |
| `AthenaAlertNotifyRetryStuck` | `athena_alert_notify_retry_pending > 0` | 20m | warning | 有通知卡在重投里发不出去 |
| `AthenaAlertNotifyDeadLetters` | `athena_alert_notify_retry_dead > 0` | 5m | critical | 有通知彻底没送达 |
| `AthenaAlertNotifyPurgeFailed` | `increase(athena_alert_notify_retry_archive_failed_total[1h]) > 0` | 10m | warning | 死信清理在失败，表会一直涨 |

`for` 的定法：

- 重投的退避是 10s→20s→40s→80s，5 次之内大约 2 分半就转死信。所以「`pending > 0` 持续 20 分钟」
  说明对端已经挂了不止一轮，不是抖动；真短故障会在 `for` 到期前自己发出去、队列清零。
- 死信不设长 `for`：它不会自己消失（30 天后才被清理），`for: 5m` 只是避免同一轮里先失败后成功时的误读。
- 清理失败只是「该删的没删」，不影响发送，给 10 分钟自愈窗口。

## 4. 手册与演练

三条各写一节进 `docs/runbook.md`（第 10 节「告警回执」里，与 `AthenaAlertUnacknowledged` 相邻），
每节按既有格式给「含义 / 第一眼看哪 / 常见原因 / 要不要停机」，并带 `runbook_url` 锚点。
`scripts/verify.sh` 的 `[runbook]` 会检查每条规则都有对应小节，`[alertmanager]` 会检查带链接。

## 5. 不做

- 不告警「清理删得太多」：`purged` 是按窗口该删的东西，删多少都不异常；
- 不对单次 `retry{result=failed}` 计数告警：一次失败是退避的正常一步，只有「卡了 20 分钟」才是问题；
- 不给 `DEAD` 做自动 replay：什么时候值得再发一次是人的判断（延续上一件的立场）；
- 不新建规则文件：告警系统自身的四条规则放在一起，值班只看一个文件就能判断「是不是告警链路坏了」。

## 6. 验证计划

- 单测 2 条（`AlertNotifyRetrySchedulerTest` 或新建 metrics 用例）：`dead` gauge 等于库里 `DEAD` 行数；
  查库抛异常时值为 `NaN` 而不是 0（0 会被误读成「没有死信」）。
- `./scripts/verify.sh --k8s-only`：`[runbook]` 告警条数 37→40、每条有 curl 与 `runbook_url`；
  `[alertmanager]` 模板与链接不破。
- 变异 1 条：把 `deadOrNaN` 的异常分支改成 `return 0` → 「查库失败是 NaN」红。

## 7. 已开发记录

**改动面**：`AlertNotifyRetryService` 构造函数多注册一个
`athena.alert.notify.retry.dead` Gauge，与 `pending` 共用 `countOrNaN(status)`（同一个 `countByStatus()`，
异常给 `NaN`）；`deploy/monitoring/prometheus/rules/athena-alert-receipt.yml` 补三条规则与文件头指标清单；
`docs/runbook.md` 第 10 节补三节（各带锚点、`curl` 与「要不要停机」）。

**测试**：alert-service 250 → **252**（单测 165 → 167，IT 不变）。两条单测钉：
`dead`/`pending` Gauge 读的就是 `countByStatus()` 的值；查库抛异常时两个都是 `NaN`。

**变异**（1 条，被抓住）：把 `countOrNaN` 的异常分支 `return Double.NaN` 改成 `return 0` →
「查库失败给 NaN」红。

**脚本**：`verify.sh --k8s-only` 全 OK——`[docs]` 告警 40 条 / curl 33 条、
`[runbook]` 三条新小节锚点齐、`[alertmanager]` 链接可跳、`[prometheus]` 规则结构可解析。
