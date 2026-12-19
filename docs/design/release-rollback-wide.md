# 回滚跨度告警（AthenaReleaseRollbackSpanWide）

## 要解决什么

[回滚跨度](release-rollback-span.md) 把「这次回滚跳了几个版本」算出来了，但它只出现在
`GET /release/rollback-targets` 的 `maxHops` 里，**要有人主动去查才有用**。

现有的四条回滚告警盯的都是「这一刻发生了什么」：

| 告警 | 盯的是 |
| --- | --- |
| `AthenaReleaseRolledBackFast` | 撤掉的那版活不到 30 分钟 |
| `AthenaReleaseRollbackUnknownVersion` | 滚回了台账里没发过的版本 |
| `AthenaRollbackSpike` | 一天内回滚次数偏多 |
| `AthenaSmokeFailedNoRollback` | 冒烟红了没人撤 |

漏掉的是这一种：**连发五版，全都撑过 30 分钟，第六天发现问题，一把退回第一版**。
四条告警一条都不会响——没撤得快、版本都发过、回滚次数不多、冒烟当时也过了。
但它的破坏力和「发出去就撤」是一个量级：中间四版的数据库迁移、配置已经落在环境里，
旧代码读不读得动新表，得单独确认。这种事该在回滚落库的那一刻就有人知道。

## 怎么做

回滚单落库后，用第六十八件那套位次算法算一次跨度，**跨度 ≥ 3 才点亮一条时间戳 Gauge**：

```text
athena.release.rollback.wide.timestamp{service="order-service"} = 1766000000
```

告警 `AthenaReleaseRollbackSpanWide`：

```promql
time() - max by (service) (athena_release_rollback_wide_timestamp) < 3600
```

值 = 那张回滚单的收尾时间（epoch 秒），`for: 0m`，一小时后表达式自然变假。

## 为什么不直接挂一个数值 Gauge

最直觉的写法是 `athena.release.rollback.span{service} = 5`，规则写 `span >= 3`。
但它是**常驻**的：这次回滚跨度 5 点亮之后，只要没人再回滚，它就一直挂着 5，
告警就一直响——不是「发生了」而是「还记得」，变成一条永远关不掉的噪声。

时间戳 Gauge 自带过期：一小时后 `time() - ts < 3600` 自然变假，不需要任何人去确认。
这与已有的五条回滚指标（冒烟结论、冒烟结束、回滚、快速回滚、未知版本）完全同形，
看板、规则、手册的解释都不必换一套语言。

跨度的数值本身仍然可查：`GET /release/rollback-targets?application=&days=` 的 `maxHops`。
「最近一次是多少」是读数，「什么时候发生过」才是告警。

## 为什么阈值是 3

跨度 2 = 连发两版后一把退回，这是很普通的操作（一版改动 + 一版修 bug）。
跨度 3 起才谈得上「一次上了太多」，也才值得在回滚的那一刻把人叫起来。
阈值做成常量 `WIDE_ROLLBACK`，和 `FAST_ROLLBACK`（30 分钟）一样只在一个地方定义。

## 复用第六十八件的口径，不另起一套

- 跨度是**版本位次差**，不是发布条数差：同一镜像发三次仍是一版；
- `revision` 与 `image_tag` 两种写法都指向同一个位次，回滚单填哪个都能算；
- 两端任一端认不出就是 `null`——**算不出不是 0**，不点亮。`0` 是「原地回滚同一版」，
  同样不该点亮。

「撤的是哪一版」直接复用 `findReleaseBefore`（快速回滚判定已经查过一次），
它的 `ReleaseRollbackSource` 本来就带着 `revision` 与 `image_tag`，不必再查一次。

为了让指标层能算跨度，`versionPositions` 与 `hops` 从 `ReleaseReportService` 的私有静态
提到包级工具 `ReleaseVersionSpans`：指标层与结算层都调它，依赖方向是「都依赖纯函数」，
而不是「指标反过来依赖业务服务」。

## 成本与失败面

每次回滚多一次查询：`findReleaseSequence(application)`，按服务过滤、按 id 升序，
量级是「这个服务发过多少次版」，几十到几千行。`/release/rollback-targets` 仍用无参版本
（它要跨服务），两条路径共用 `versionPositions`。

查库失败只打 warn，**不点亮、也不让回滚单失败**：回滚单此时已经落库，
指标算不出是「没结论」，不能变成「你跳了三个版本」的误报，更不能让运维以为回滚没成功。

一个容易误会的地方：这个服务的六条 Gauge 是一起建的，所以「没点亮」表现为值停在 `NaN`，
而不是 series 不存在。查面板要认值，别拿 `absent()` 判断——`absent()` 只在「这个服务一张单子都没有」时为真。

## 和「快速回滚」一起看

两条同时响 = 连发几版、每版都活不到 30 分钟、最后一把退回。这是最该停手的一种：
先确认回滚后旧代码读不读得动中间版本留下的迁移，再改发布节奏。四象限见
[回滚跨度](release-rollback-span.md#和快速回滚一起看)。

## 不做

- 不改表结构：跨度是算出来的，不落列；
- 不进 `GET /release/history` 的每一行：一次历史查询要为每行算跨度，代价与收益不成比例；
- 不做跨服务比对：不同服务的版本序列不可比；
- 不加数值 Gauge（理由见上）；
- 不做「跨度 ≥ 3 就阻止发布」：告警是提醒人去判断，闸门留给发布脚本自己的检查。
