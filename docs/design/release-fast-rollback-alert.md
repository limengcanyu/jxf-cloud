# 快速回滚告警：发出去半小时就被撤

上一件把「撤掉的那版活了多久」算进了 `/release/stats`，但那是**人去看**的。真正需要被叫醒的场景是：
一版发出去不到半小时就被回滚——这基本等于「冒烟通过了、线上不对」，是发布流程本身漏了检查，
一天里出现两次就该停下来复盘，而不是等周会看统计。

现有告警都覆盖不到它：

- `AthenaReleaseSmokeFailed` 看的是「冒烟没过」——快速回滚恰恰是**冒烟过了**的那一类；
- `AthenaReleaseRollbackOverdue` 看的是「红了没人管」——它是坏版本被撤，属于处置成功。

## 1. 指标

新增第四条发布 Gauge（与已有三条同族、同 `service` 标签、同样没有 `_seconds` 后缀）：

| 指标 | 值 |
| --- | --- |
| `athena_release_rollback_fast_timestamp{service}` | 最近一次「快速回滚」的收尾时间（epoch 秒）；从未发生过则不输出值（NaN） |

「快速回滚」= 这张回滚单撤掉的那版发布，从 `finished_at` 到这次回滚 `finished_at` 不足 **30 分钟**。
判定用的是与详情 `rolledBackFrom`、统计 `rollbackSamples` 同一个「前一版」口径（同服务、id 更小的最近一条发布），
三处不会各说各话。

为什么是时间戳而不是 0/1：`1` 会一直挂着直到下次回滚，人分不清「刚刚」还是「昨天」；
时间戳配上 `time() - x < 3600` 就自动恢复，也不需要在服务端维护窗口。

为什么配不上前一版就不记：库刚建就机械地回滚一次，说明不了发布质量。这种情况只进 `rollbacks` 计数。

## 2. 告警

`athena-release.yml` 新增一条（同一个规则组，文件数、组数都不变）：

```yaml
- alert: AthenaReleaseRolledBackFast
  expr: time() - max by (service) (athena_release_rollback_fast_timestamp) < 3600
  for: 0m
```

`for: 0m`：这件事发生就已经值得看一眼，没有「等它自己好」的可能。
一小时后表达式自然变假——它回答的是「**这小时内**有没有出现过快速回滚」，不是「历史上有没有过」。

## 3. 实现要点

- `ReleaseReportMetrics` 新增 `FAST_ROLLBACK = Duration.ofMinutes(30)`、`recordFastRollback(record, releasedAt)`
  与 `athena.release.rollback.fast.timestamp` 这条 Gauge；构造时对每服务最近一条回滚做一次回填
  （进程重启后规则不会因为「内存里没值」而失明），回填失败仍只打 warn。
- `ReleaseReportService.recordRollback(...)` 插入拿到主键后调一次
  `findReleaseBefore(app, id)`，把「前一版的 finishedAt」交给指标层判定；配不上就传 `null`。
- 判定阈值放在指标层（30 分钟），不散在服务、规则、面板三处。
- 看板 `最近发布` 行加一个 stat 面板「最近一次快速回滚」，`time() -` 之后按小时数着色。

## 4. 验收清单

1. `ReleaseReportMetricsTest`（新文件，用 `SimpleMeterRegistry`）：间隔 10 分钟 → Gauge 有值且等于回滚时间；
   间隔 2 小时 → 不加值（NaN）；`releasedAt` 为 null → 不加值；构造时按最近一条回滚回填；回填抛异常只 warn、
   不影响构造。
2. `ReleaseReportIntegrationTest`：真库真 HTTP —— 报一份 `finishedAt` 为 5 分钟前的发布再回滚，
   `fast-service` 的 Gauge 有值；另一个服务报三天前的发布再回滚，它的 Gauge 仍是 NaN。
3. `verify.sh --no-k8s` 全绿：`[monitoring]` 指标数 +1、`[metrics]` 发布指标 4 条、`[runbook]` 告警 35 条、
   `[docs]` 数字对账同步（34 → 35）。
4. 文档同步：`docs/design/README.md` 索引、`docs/runbook.md`（新小节 + 第 9 节）、`README.md`、`TESTING.md`。
