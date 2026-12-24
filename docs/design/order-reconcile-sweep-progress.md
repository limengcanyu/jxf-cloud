# 一圈扫了多少、走了几轮

## 1. 目标

上一件让定时对账带游标一圈扫全表。现在端点上只有 `sweepFromId`（下一轮从哪个 id 往下扫）与
`nextRunAt`，值班想回答「这一圈走到哪了、还要多久」得自己心算：不知道这一圈已经走了几轮、扫过多少笔。

状态本来就在调度器手里——每轮的 `report.scanned()` 都被丢掉了。这件把它记下来。

## 2. 现场

```
GET /order/reconciler            # source=CACHED
{ sweepFromId: 81234, nextRunAt: "...", report: { scanned: 500, ... } }
```

`report.scanned` 只说明**这一轮**看了 500 笔；`sweepFromId` 只说明**下一轮**从哪开始。三个数拼不出
「这一圈一共扫了多少」——而「一圈多久跑完」恰恰决定「三个月前的单什么时候才会被对到」。

## 3. 口径

在 `OrderReconcileSweep` 里加三个读数，只在成功轮上更新：

| 字段 | 含义 | 何时变化 |
| --- | --- | --- |
| `sweptSinceWrap` | **这一圈**已经扫过多少笔 | 每轮 `+= report.scanned()` |
| `roundsSinceWrap` | **这一圈**已经跑了几轮 | 每轮 `+1` |
| `wraps` | 累计**完整跑完**过几圈 | 回卷时 `+1`（空表回卷不算，见第 5 节） |

回卷时（扫到底 / 空页 / 扫到 id=1）前两个归零，`wraps` 加一，并打一条总结日志：

```
订单履约对账：一圈扫完，共 12 轮、6000 笔，回到最新
```

端点读缓存的那份视图加三个字段 `sweptOrders` / `roundsSinceWrap` / `wraps`；现查那份仍是 `null`
（现查不是一圈，没有进度可言）。

## 4. 为什么不报「还剩多少」

要算剩余就得知道总单量，那是一条 `SELECT COUNT(*)`（十万行以上是实打实的扫描）。两个理由不做：

- **每小时一次全表 count 换一个展示字段，不值**——归档那边 `countRows()` 是必须的（它要判断「只增不减」），
  这里是可选的；
- **count 出来也不准**：下单一直在写，`sweepFromId` 往下走的同时总数在涨，算出来的百分比会倒退。

改成报「已经走了多少」：值班拿这一圈已扫的笔数 ÷ 轮数就是每轮速度，再拿它跟表行数（他自己知道）
一比就有数了；不替他做一次会撒谎的除法。

## 5. 边界

- **空表回卷不算一圈**：`scanned=0` 时回卷只把游标置空，不 `wraps++`，也不打「一圈扫完」——否则空表
  的集群每小时刷一个「跑完一圈」，`wraps` 直接失去含义；
- **失败轮与跳过轮不改任何读数**：没扫过就是没扫过，与游标不动同一个道理；
- **重启归零**：都是内存读数，与游标、轮次缓存一样重启即空；
- **多副本各算各的**：每个实例的 `wraps` 只是它自己跑的圈数，不做聚合（不做多副本协调是上一件的既有结论）。

## 6. 谁读谁写

| 位置 | 变化 |
| --- | --- |
| `OrderReconcileSweep` | 三个 `AtomicLong`/`AtomicInteger` 读数；`advance` 里更新，回卷分支归零并打总结日志；`wraps` 只在「扫满以后回卷」时加 |
| `OrderReconcileView` | 加 `sweptOrders`、`roundsSinceWrap`、`wraps` 三个字段；`cached(...)` 带，`live(...)` 为 `null` |
| `OrderReconcilerController` | 把三个读数塞进缓存视图（现查仍 `null`） |
| `OrderReconcileScheduler` | 不变（读数由 sweep 自己维护） |

## 7. 看得见吗

只有端点读数与日志，不加 Counter、不加 Gauge、不加告警——理由与上一件相同：这块慢不伤任何线上请求，
加了告警只会在单量大的集群上长期亮着。

## 8. 测试与验收

`OrderReconcileSweepTest` 补 4 例：

1. **累加**：两轮各 500 笔 → `sweptOrders=1000`、`roundsSinceWrap=2`、`wraps=0`；
2. **回卷归零**：扫满一轮后遇到不满一页 → `sweptOrders=0`、`roundsSinceWrap=0`、`wraps=1`；
3. **空表不算一圈**：`scanned=0` 回卷 → `wraps` 仍是 0；
4. **失败轮不动读数**：先跑一轮成功（500/1），再让对账抛异常 → 读数不变。

`OrderReconcilerControllerTest` 那条「缓存带游标」的用例顺带断言三个新字段（现查仍为 `null`）。

变异（必须实测）：

① 回卷时忘了把 `sweptOrders` 归零 → 第 2 条红；
② 空表回卷也 `wraps++` → 第 3 条红；
③ 失败轮也调用 `advance` 累加 → 第 4 条红。

## 9. 不做的事

- 不查 `COUNT(*)` 报百分比（见第 4 节）；
- 不把读数落表、不做多副本聚合；
- 不加指标与告警、不把它们放进告警通知模板（`AthenaOrderFulfillmentMismatch` 的正文不改）；
- 不改上一件的游标规则、不动端点现查语义、不动库存侧。
