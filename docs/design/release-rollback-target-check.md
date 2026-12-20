# 回滚目标核对率

## 问题

第六十六件给「回滚到一个台账里没发过的版本」加了告警：回滚单落库那一刻拿 `rolledBackTo` 反查 `release_record`，
查不到就点亮 `athena_release_rollback_unknown_version_timestamp`。告警解决的是「刚发生、要立刻知道」，
但值班复盘时还有三个问题它答不了：

- 「这个服务这一个月回滚了 40 次，其中几次滚到了查不到的版本」——告警只保留最近一小时，翻不回去；
- 「`unknown` 是偶发还是这个服务一直在手工 `rollout undo`」——一小时的窗口看不出趋势；
- 「`rolledBackTo` 没填的回滚单有多少」——那些单子**根本没法核对**，既不算命中也不算不命中，告警也不响，
  但它们同样意味着「台账不完整」，需要有人看见这个数。

数据都在库里，缺的是一个按服务聚合的读数口。

## 做法

新增端点：

```
GET /release/rollback-targets?days=7
GET /release/rollback-targets?days=30&application=order-service
```

返回数组，每个服务一行：

| 字段 | 含义 |
| --- | --- |
| `application` | 服务名 |
| `rollbacks` | 窗口内回滚单数（`kind=rollback`），含没填目标的 |
| `checked` | 其中**填了** `rolledBackTo`、真的核对过的 |
| `known` | 核对通过：目标版本在发布台账里查得到 |
| `unknown` | 核对不通过：查不到（就是告警点亮的那些） |
| `unfilled` | 压根没填 `rolledBackTo`：无从核对，既不算命中也不算不命中 |
| `hitRate` | `known / checked`，两位小数；`checked=0` 时为 `null` |
| `lastUnknownAt` | 最近一次核对不通过的回滚收尾时间；没有则 `null` |

`unfilled` 是 `rollbacks - checked` 的那个数，但**单独给字段**：`unknown` 与 `unfilled` 看着都是「没核对上」，
要改的东西完全不同——前者是「填了但台账里查不到」，得查是不是版本登记错、单子填错或压根没发过；
后者是「没填」，改的是填单习惯（多半是流水线模板缺了 `--rolled-back-to`）。
两者混在一个数里，人只能挨条翻单子才知道该动哪儿。

排序：`unknown` 倒序 → `application` 正序。第一个键让「最不可信的服务」排最前，第二个只为相等时不抖。

### 判定复用告警那一个函数，不另写 SQL

核对用的是 `ReleaseReportRepository.hasReleaseWithVersion(application, version)`——第六十六件为告警写的那个方法
（同服务、`kind=release`，`revision` 或 `image_tag` 命中一个就算发过）。这一点是设计约束，不是顺手：

**读数和告警必须是同一个判定**。如果这里另写一条 SQL（比如漏了 `image_tag` 那一支），就会出现
「这个口说 100% 命中、`AthenaReleaseRollbackUnknownVersion` 却在一小时里响过两次」——两个数字都对着不同的真相，
查的人先怀疑数据，再怀疑自己。

窗口内同一服务的同一个目标版本会被核很多次（回滚到同一版是常事），服务层按 `(application, rolledBackTo)` 去重后再查库，
一次窗口查询通常只有几条 `hasReleaseWithVersion`。

### 为什么 `hitRate` 无样本是 `null`

`known=0` 且 `checked=0` 时，`0.0` 会被读成「一次都没命中」——那是相反的意思（一次都没**核对**）。
和 `avgRollbackAfterMinutes` 的口径一致：没有样本就是 `null`，让调用方看见「没有」，而不是自己编一个 0。
`checked` 字段同时给出，所以就算不看 `hitRate` 也知道分母。

### 窗口口径

`days` 默认 7、上限 30、非正数按默认，与 `/release/stats`、`/release/operator-stats` 共用 `clampDays` / `requireApplication`。
三个口看同一个窗口，数字才对得上。

## 不做

- **不加 `sinceHours`**：本口是趋势读数（「这一个月几次对不上」），而回滚一天也就几次，按小时的窗口几乎总是空的
  ——空窗口读不出趋势，只会让人以为接口坏了。要按小时看某一次，用 `/release/history?kind=rollback&sinceHours=`。
- **不写指标**：与 `/release/stats` 同一个取舍——统计值随查询窗口变化，做成 Gauge 会得到一个「看板上永远在改的数」，
  真要进图，看板上已有 `athena_release_rollback_unknown_version_timestamp` 回答「最近一次是什么时候」。
- **不缓存核对结果、不落库**：台账会变（补传一张发布记录就能让旧回滚单从 `unknown` 变成 `known`），
  缓存就是把「现在」和「当时」混在一起；每次现算，量级是「窗口内回滚单数」。
- **不改表结构**：`rolledBackTo` 仍然只在 `report_json` 里，加列是另一件事（要迁数据、要处理历史空值），本件不碰。
- **不按人切**：一个人手工回滚到未知版本 vs 另一个人的单子填错，结果都是一样的「台账对不上」；
  真要看人，`/release/history?kind=rollback` 每行都带 `operator`。

## 测试

1. `ReleaseReportServiceTest`：
   - 三张回滚单（一填了能查到、一填了查不到、一没填）→ `rollbacks=3` / `checked=2` / `known=1` / `unknown=1` /
     `unfilled=1` / `hitRate=0.5`，`lastUnknownAt` 是那张查不到的时间（没填那张不算）；
   - 同一服务同一目标版本出现两次 → `hasReleaseWithVersion` 只被调一次（去重）；
   - 全都没填目标 → `checked=0`、`unfilled=1`、`hitRate` 是 `null`、`lastUnknownAt` 是 `null`；
   - 排序：`unknown` 多的排前面；
   - 非法 `application` 400 且不查库。
2. `ReleaseReportIntegrationTest`：一个服务发一版 `revision=7`，再回滚三次（到 `7` 命中、到 `41` 不命中、不填目标）
   → `rollbacks=3` / `checked=2` / `known=1` / `unknown=1` / `hitRate=0.5`；
   另一个服务只回滚到没发过的版本 → 排第一（`unknown=1` 但 `checked=1`），验证排序与隔离；
   只撤过一次且没填目标的服务 → `checked=0` / `unfilled=1` / `hitRate=null`（「没填」不许混进 `unknown`）。
3. 有效性验证：① 把 `unknown` 的累加挪到 `known` 分支 → 单测的 `unknown`/`hitRate` 断言红；
   ② 去掉 `(application, rolledBackTo)` 去重（每次都查库）→ 去重那条单测红；
   ③ 把 `tally.unfilled++` 挪回 `unknown`（即 `unknown++`）→ `unfilled` 的两条单测与两条集成断言红。