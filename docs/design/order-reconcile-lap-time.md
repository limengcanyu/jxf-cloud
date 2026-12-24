# 上一圈是几点跑完的

## 1. 目标

上一件把「这一圈扫了多少、跑了几轮」摆了出来，`wraps` 是个只增不减的计数。可值班真正要回答的是另一句：
**「现在这份对账结论，最后一次把全表看一遍是什么时候？」**

`wraps=3` 说不了这句话——它可能是刚刚跑完的第三圈，也可能是开机至今跑过三次、此刻正卡在某页失败上
（游标不动、`sweptSinceWrap` 也不动，唯一还在动的是 `ageMinutes`，那是**单轮**的新鲜度，不是**整圈**的）。
这件给 `wraps` 配一个时间戳：`lastLapAt`。

## 2. 现场

```
GET /order/reconciler            # source=CACHED
{ sweepFromId: 81234, sweptOrders: 6000, roundsSinceWrap: 12, wraps: 3, ... }
```

读得出「这一圈走了 12 轮 6000 笔、历史上跑完过 3 圈」，读不出「第 3 圈是哪天跑完的」。而判断一份结论够不够新，
靠的恰恰是它：账本归档窗口 180 天，一圈若是跑了 200 天才回卷，那 180 天之前的那些单其实从没被对到过。

## 3. 口径

`OrderReconcileSweep` 加一个字段：

| 字段 | 含义 | 何时变化 |
| --- | --- | --- |
| `lastLapAt` | **最近一次完整跑完一圈**的时刻 | 回卷且算一圈时写成 `now`；其余不动 |

- 写入点在 `wrap(true)` 里，与 `wraps++` 同一处、同一行之后，两者永远对应（`wraps=0` 时它就是 `null`）；
- 空表回卷走 `wrap(false)`，**不写**：没扫过任何一笔，「跑完一圈」无从谈起；
- 失败轮、跳过轮不写（与游标、`sweptSinceWrap` 同一规则）。

端点读缓存的那份视图加 `lastLapAt`；现查仍是 `null`（现查不是一圈）。

`now` 的来源：`wrap` 由 `advance` 调用，而 `advance` 只有 `report` 和 `pageSize` 两个入参。用 `report.checkedAt()`
而不是自己取一次钟——它就是这一轮的报告时刻，语义上是「这一圈最后一轮是什么时候看的」，比 `Instant.now()` 更贴切
（也省得在测试里为时间注入发愁）。`advance` 已经是包内可见，签名不动。

## 4. 为什么只记「上一圈跑完的时刻」，不记「上一圈扫出多少不一致」

顺手能记的东西不少：上一圈总扫笔数、上一圈跑了几轮、上一圈扫出多少不一致。前两个等于把 `sweptSinceWrap` /
`roundsSinceWrap` 在回卷时**别清零**、另存一份；最后一个要在回卷时把整圈的不一致数累加。

不做，理由是这些数的用途与代价不匹配：

- **「上一圈扫出多少不一致」会误导**：同一笔不一致会在下一圈再被扫出来，它不是「只报一次」的增量。要看
  有没有在收敛，得看这条不一致**连续几圈**都在，那是一个落表的问题（第 9 节），不是加一个累加器。
- **「上一圈扫了多少/几轮」与现读数重复**：值班关心的是**下一圈多久跑完**，那用这一圈的进度推，比拿上一圈的
  历史数字猜更准（表在长大）。
- 每多一个跨圈读数，就多一个「重启后它变 `null`、但 `wraps` 还在」的不一致组合。时间戳只有一个，含义只有一句，
  坏了也能一眼看出来（比 `wraps` 更早、或者干脆比 `checkedAt` 还新都不对）。

## 5. 边界

- **重启就丢**：`lastLapAt` 与 `wraps` 一样在内存里，重启后两者一起归零、一起 `null`，不会出现「圈数有、时间没有」的
  半截状态——除了 `wraps>0` 之后进程重启，那是两者同时清零；
- **不是「这一圈开始时刻」**：要算「这一圈跑了多久」得用 `lastLapAt` 与上一次的差，或者干脆等它跑完；设计上不提供
  开始时刻，因为进程重启后那个时刻根本不存在（游标也是空），凭空给一个会骗人；
- **多副本各算各的**：每个实例只知道自己跑完的圈，不做聚合（既有结论）；
- **时区**：与 `checkedAt` 一致，用报告里的 `ZonedDateTime`，序列化口径不变。

## 6. 谁读谁写

| 位置 | 变化 |
| --- | --- |
| `OrderReconcileSweep` | `AtomicReference<ZonedDateTime> lastLapAt`；`lastLapAt()` 公开；`wrap(true)` 里用 `report.checkedAt()` 写 |
| `OrderReconcileView` | 加 `lastLapAt` 字段；`cached(...)` 带、`live(...)` 与三参旧构造恒 `null` |
| `OrderReconcilerController` | `cachedView(round)` 多传一个 `sweep.lastLapAt()`，`sweep` 为空时传 `null` |

改 `advance` 的位置只有一处（`wrap` 里拿 `report.checkedAt()`），不动游标推进逻辑。

## 7. 看得见吗

端点上多一个字段，没有新告警、没有新指标：

- **不按「多久没跑完一圈」告警**：一圈的时长由页大小、执行间隔、表行数共同决定，定不出一个通用的阈值；定低了天天叫，
  定高了等于没有。值班要判断的时候直接看 `lastLapAt` 与 `roundsSinceWrap`。
- **不加 Gauge**：这些是「读的时候顺手带出来」的视图字段，不是持续上报的量（既有结论：不加缓存 Gauge、不预热）。

日志不变：`wrap(true)` 那条「一圈扫完」已经带了轮数与笔数，`lastLapAt` 就是它自己的时间，不必再打一遍。

## 8. 测试与验收

`OrderReconcileSweepTest`（现 11 例）加 3 例：

1. `lapTimeRecordsWhenWrapped`：两轮 500 笔扫满后回卷，`lastLapAt` 等于最后一轮的 `checkedAt`，且 `wraps=1`；
2. `lapTimeUntouchedOnEmptyPage`：空页回卷后 `lastLapAt` 仍是 `null`（与 `wraps` 保持一致）；
3. `lapTimeKeepsOnFailure`：成功轮推进后再跑一轮失败，`lastLapAt` 不变（不能因为这一轮没跑成就把「上次跑完」抹掉）。

`OrderReconcilerControllerTest` 那条缓存视图用例顺带断言 `lastLapAt` 在缓存里有值、现查为 `null`。

变异（每条都要让至少一例红）：

- 把 `wrap(false)` 也写 `lastLapAt` → 第 2 例红；
- 写成 `ZonedDateTime.now()` 而非 `report.checkedAt()` → 第 1 例红（时间对不上）；
- 失败轮也写 `lastLapAt` → 第 3 例红。

验收：order 模块 92 → 95 条全绿；`./scripts/verify.sh --k8s-only` 退出 0；文档数字口径不变。

## 9. 不做的事

- 不记「上一圈扫了多少笔 / 跑了几轮」（与现读数重复，第 4 节）；
- 不记「上一圈扫出多少不一致」（误导来源，且是落表问题）；
- 不提供「这一圈开始时刻」，不算「这一圈跑了多久」；
- 不落表、不做多副本聚合、不加告警与指标；
- 不改页大小、不改执行间隔、不动 `sweepFromId` 与 `sweptOrders` / `roundsSinceWrap` / `wraps` 的语义。

## 10. 开发记录

落地：`OrderReconcileSweep` 加 `AtomicReference<ZonedDateTime> lastLapAt`，`lastLapAt()` 公开；`wrap` 的签名
从 `wrap(boolean)` 变成 `wrap(boolean complete, ZonedDateTime finishedAt)`，`advance` 三处调用都把
`report.checkedAt()` 传下去，只有 `complete=true` 那条路才写。`OrderReconcileView` 加 `lastLapAt`，
`cached(...)` 由六参变七参、`live(...)` 与三参旧构造恒 `null`；控制器的 `cachedView(round)` 多带一个
`sweep.lastLapAt()`。

与设计的偏差：**没有**。三处原来传 `wrap(true)` 的分支（不满一页、扫到 id=1）确实共用同一个时刻来源，
这条在实现时没有分叉的余地——`advance` 手上只有 `report`。

测试：`OrderReconcileSweepTest` 11 → 14 例（回卷写时刻、空表不写、失败轮不抹），`OrderReconcilerControllerTest`
第 7 例加两条断言（缓存里为 `null`，因为那一圈还没跑完；现查也是 `null`）。order 模块 92 → 95 条全绿。

三条变异实测有效：

1. `wrap(false)` 也写 `lastLapAt` → `lapTimeUntouchedOnEmptyPage` 红；
2. 写成 `ZonedDateTime.now()` 而不是 `report.checkedAt()` → `lapTimeRecordsWhenWrapped` 红
   （`expected: <2026-12-24T02:00+08:00> but was: <2026-12-24T10:05+08:00[Asia/Shanghai]>`），
   连带 `lapTimeKeepsOnFailure` 也红；
3. 失败分支也写一次时刻 → `lapTimeKeepsOnFailure` 红（`这一轮没跑成，不等于上一圈没跑完`）。

坑一条：`lapTimeKeepsOnFailure` 第一版把「成功一轮」与「失败一轮」写成两个 `when(reconciler.reconcileOnce(500, null))`，
后一条把前一条的桩覆盖掉，第一轮就直接抛异常——改成在同一条桩上 `.thenReturn(...).thenThrow(...)`，
让两次调用按顺序取到不同结果。这跟第二十五件那个「假数据与断言值错开」是同一类问题：**桩要按调用次数排，不能按参数区分**。

