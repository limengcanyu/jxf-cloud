# 回滚到了台账里没发过的版本

## 问题

回滚单里一直记着 `rolledBackTo`——「撤回到了哪一版」，但它只是被记下，**没人核对它是不是这个服务真发过的版本**。

`release.sh --rollback` 的 `--rolled-back-to` 是手填的（从发布单或 `/release/versions` 的 `lastRevision` 抄过来）：

- 抄错一位：`--rolled-back-to 14` 写成 `41`；
- 或者滚回一个没经过发布链路的版本：手工 `kubectl set image` 部署的、别人临时推上去的——那版**从来没冒烟过**；
- 甚至复制粘贴了别的服务的 revision。

这几种情况下回滚单都照常落库、`/release/stats` 的 `rollbacks` 照样加一、冒烟报告全对得上——
但「回滚到一个没扫过的版本」这件事不会在任何地方冒出来。等出问题再去翻 `release_record` 才发现，太晚。

## 做法

回滚单落库那一刻，拿 `rolledBackTo` 去 `release_record` 里反查：

```sql
SELECT 1 FROM release_record WHERE application = ? AND kind = 'release'
  AND (revision = ? OR image_tag = ?) LIMIT 1
```

- 查到了 → 这个版本发过，不管多久以前（**不限时间窗**，滚回三个月前的版本也算数）；
- 查不到 → 「滚到了台账里没发过的版本」，记下这条回滚的时间；
- `rolledBackTo` 没给（老调用方 / 手工补记录没写版本）→ **不查、不报**：「不知道滚回哪版」是正常形态，不是一个值得叫醒人的事实。

`revision` 或 `image_tag` 命中任意一个都算：`rolledBackTo` 的口径本来就是「revision 号或镜像 tag」，
两种写法并行。匹配是精确字符串（大小写敏感，`@sha256:` 不折叠），与 `?image=` 的过滤一致。

### 指标

新增第五条发布 Gauge（与已有四条同族、同 `service` 标签、同样没有 `_seconds` 后缀）：

| 指标 | 值 |
| --- | --- |
| `athena_release_rollback_unknown_version_timestamp{service}` | 最近一次「滚到了台账里没发过的版本」的回滚收尾时间（epoch 秒）；没有过则不输出值（NaN） |

没触发时不建值（NaN 不算样本），与 `athena_release_rollback_fast_timestamp` 同一套逻辑：
写成 0 会让 `time() - 0 < 3600` 上线即恒真。

### 告警

`athena-release.yml` 同一个规则组多加一条（文件数、组数都不变）：

```yaml
- alert: AthenaReleaseRollbackUnknownVersion
  expr: time() - max by (service) (athena_release_rollback_unknown_version_timestamp) < 3600
  for: 0m
```

`for: 0m`：已经发生的事，没有「等它自己好」的可能；一小时后表达式自然变假——
它回答的是「**这小时内**有没有出现过」，不是「历史上有没有过」（与快速回滚告警同一口径）。

### 启动回填

`ReleaseReportMetrics` 构造时对每服务最近的**回滚**记录再核一次：从 `report_json` 里取 `rolledBackTo`
（没有独立列），查不到就点亮 Gauge。不然重启后规则要失明到下一次回滚。
回填查库失败只 warn，服务照样起得来。

## 已知的误报面（写在前面）

1. **加 `revision` / `image_tag` 两列之前的老发布**：那批记录这两列是 `NULL`，匹配不上。
   升级后第一次滚回「升级前发的版本」会被点名。看一眼 `/release/history?application=&kind=rollback`
   的 `finishedAt` 与 `revision`，确认是过渡期那批即可忽略——告警一小时后自己消失。
2. **手工 `kubectl rollout undo` 撤回一个从未走过 `release.sh` 的版本**：确实该点名，这正是它要抓的。
3. **补传回滚记录时把 `rolledBackTo` 填错**：也会点名。正好，填错比不填更危险。

## 不做

- **不改表结构、不在 history / record 上加字段**：判定只在落库那一刻 + 启动回填做一次，
  不扫全表、不加定时任务。
- **不把结果回写进回滚记录**：`record_json` 是入参原文，掺进派生结论，补传/重放时两份就对不上了。
- **不告警「滚回到了一个很旧的版本」**：只要是发过的版本，滚回去是合法权益（回滚到上上个稳定版）；
  「旧」不是错。
- **不调 `/release/versions` 的台账**：那是按镜像聚合的窗口视图；这里要的是「历史上有没有过这个 revision」，
  一个精确查询更直接，也不会被窗口截断。

## 测试

1. `ReleaseReportMetricsTest`：`hasReleaseWithVersion` 返回 false → `checkRollbackTarget(rollback, "41")`
   点亮 Gauge 且值等于回滚时间；返回 true → 不建值（NaN / 无 series）；`rolledBackTo` 为 null → 一次都不查库；
   查库抛异常 → 只 warn、不点亮；启动回填：最近一张回滚单的 `rolledBackTo` 在台账里查不到 → 重启后 Gauge 仍亮着。
2. `ReleaseReportIntegrationTest`：真库真 HTTP —— 发一版（`revision=43`、镜像 `…:1.4.0`）再回滚到 `41`（没发过）
   → Gauge 有值；另一服务发一版（`revision=7`）再回滚到 `7` → Gauge 仍是 NaN（能按 revision 认出来）；
   第三个服务回滚到它的镜像 tag → 也是 NaN（`image_tag` 那条路也认）。
3. 有效性实测：把 Repository 的 `OR image_tag = ?` 删掉 → IT 里「按 tag 回滚」那条红；
   把 `checkRollbackTarget` 里 `if (!repository.hasReleaseWithVersion(...))` 取反 → 单测与 IT 全红。
4. `verify.sh --no-k8s` 全绿：`[metrics]` 发布指标 5 条、`[runbook]` 告警 36 条、`[docs]` 数字对账同步。