# 漏填还在不在继续

## 1. 要解决的问题

第八十六件把 `unfilled` 从 `unknown` 里拆了出来，看板能看出「这个服务漏填过 20 次」。但 `unfilled` 是**窗口内累计**，一个数里混着两种完全不同的事实：

- 三个月前漏过 20 次、最近每次回滚都填了 → 数还是 20，人以为还在漏；
- 昨天又漏了两次 → 数只大 2，看着「比那个 20 的好」，其实正在漏。

累计数回答的是「历史上漏了多少」，不回答「现在还漏不漏」。窗口只有 7 天（最多 30 天），旧记录会自己滑下去，可看板上看不出**上一次漏填是多久以前**。

和 `lastUnknownAt` 当初解决的是同一类问题：`unknown` 说「查不到几次」，`lastUnknownAt` 说「最近一次是什么时候」——只是这次换个方向，从「填了查不到」换到「压根没填」。

## 2. 做什么

`/release/rollback-targets` 每行多一个 `lastUnfilledAt`：窗口内**最近一次**没填 `--rolled-back-to` 的回滚收尾时间（`rolledBackAt`）；一次都没漏填是 `null`。

字段挨着 `lastUnknownAt` 放，两者口径一致——都取最近那一单的时间，不看次数。

## 3. 为什么认 `rolledBackAt` 而不是入库时间

台账里能对上的是「这次回滚什么时候收的尾」，不是「这行什么时候写进库」。同一 `requestNo` 补传一次会刷新入库时间，可那次回滚还是原来那次；用入库时间会把「上周漏的那次」显示成「刚才漏的」，恰好把要判断的东西判断反了。

## 4. 不改的

| 项 | 为什么不动 |
| --- | --- |
| `hitRate` 口径 | 仍是 `known/checked`，`unfilled` 不进分母——没填就无从核对，不该拉低命中率 |
| 排序 | 仍按 `unknown` 倒序。漏填是填单习惯，「填了查不到」才是数据问题，前者不该把行顶到最前抢注意力 |
| 端点/指标/告警 | 沿用「统计不写指标」的决定，只是把已有读数补一列 |

## 5. 顺手修的：集成测试里的时间炸弹

跑回归时 `statsCountsReboots` 与 `versionLedger` 两条红，返回 `data: []`。原因不在本件改动：`ReleaseReportIntegrationTest` 里 48 处硬编码 `2026-12-13T12:00:00Z` 这类时间，而 `/release/versions`、`/release/stats` 默认按 7 天窗口过滤——到今天（12-20）`12-13 12:00` 正好落到窗口外，整批数据查不到。

修法：加一个 `at(daysAgo, hour, minute)` 生成「N 天前的 HH:mm（UTC）」，57 处字面量换成 `at(3, …)`（原 12-13）/`at(2, …)`（原 12-14，存活时长那几条），冒烟报告模板里的 `startedAt` 改成 `%s` 占位。绝对日期在滚动窗口上必然过期，这类断言不该出现写死日期。

## 6. 验证

- 单测 67 条（`ReleaseReportServiceTest`）：新增 `rollbackTargetsCarriesLastUnfilledAt`——两次漏填取晚的那次、只填不漏是 `null`、漏填不污染 `lastUnknownAt`；`rollbackTargetsCountsHitAndMiss` 与 `rollbackTargetsWithoutTargetHasNoRate` 各补断言。
- IT 40 条全绿（MySQL 8.4 容器，`ReleaseReportIntegrationTest`）：`rollbackTargetsCountHitMissAndUnchecked` 与 `rollbackSpansAcrossVersions` 各补 `lastUnfilledAt` 断言。

有效性实测：把 `run.rolledBackAt().isAfter(tally.lastUnfilledAt)` 的判断去掉（只留「第一次赋值」）→ 单测「取晚的那次」红；还原后全绿。