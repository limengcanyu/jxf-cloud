# 对账结论留在内存里

## 1. 目标

让**告警响的时候**，值班能看到「那一轮到底查出了哪几笔」，而不是一个数字。

## 2. 现在的问题：告警响的时候现场已经变了

`AthenaOrderFulfillmentMismatch` 的表达式是 `athena_order_reconcile_last_mismatch > 0 for 10m`。
值班看到它，要回答两个问题：**哪几笔**、**现在还在不在**。今天只有 `GET /order/reconciler` 一条路，
而它是**现查**：默认 `maxId = 当前最大 id`、`limit = 500`。三个场景都栽在这上面：

| 场景 | 现查看到的结果 | 真实情况 |
| --- | --- | --- |
| 值班晚了两小时，中间有人手工补扣 | 一切正常（`total=0`） | 两小时前真有 3 笔缺扣，是这轮之后的动作补上的 |
| 值班第二天才看，期间又下了 600 笔单 | 扫的是**新的** 500 笔，老的 3 笔已经滑出窗口 | 那 3 笔还在，只是不在 `maxId` 往下 500 笔里了 |
| 库存服务一直在熔断 | 503，什么都没有 | 上一轮成功时的那份明细，本来就是判断「问题还在不在」的基线 |

第一条最要命：**告警是「曾经有过」的证据，现查是「现在没有」的证据**，两个都真，但拿后者去否前者，
等于把人叫起来又告诉他没事。第三条则是反过来的：失败轮除了 `failed` 计数和一行日志，什么都没留下，
事后连「那一轮为什么没结论」都只能翻日志时间戳。

## 3. 为什么放内存，不落表

落表要建表、要迁移、要归档、要清理窗口——这三件事上一件（账本归档）刚做完，知道它的成本。
而对账结论的用途只有一个：**告警响后那几天，让人能翻回去看一眼**。这不需要跨重启、不需要跨副本、
不需要查询能力。

所以：`ArrayDeque` 有界，进程内存，重启即空。重启后告警如果还在，下一轮调度（最多 24h 后，
或者值班手动点一次端点）会重新产出结论——**「缓存空了」不等于「问题没了」**，这一点写进 runbook 的处置步骤里。

也刻意不做「结论落表」：落表就开始腐坏（谁修的、修了没有、这条还算不算），
而这套东西的价值恰恰在于它只陈述「某一轮查到了什么」。

## 4. 缓存记的是轮次，不是报告

失败轮也要留痕，所以条目不是 `OrderReconcileReport`，而是一条轮次记录：

```java
public record OrderReconcileRound(int round, ZonedDateTime startedAt, long durationMillis,
                                  boolean success, String failureMessage, OrderReconcileReport report) {
}
```

- `round`：进程内递增的轮次号（重启归 1）。日志、响应里都用它对齐「第几轮」。
- `success=false` 时 `report` 为 `null`、`failureMessage` 有值（截断 200 字符，尾部 `…`）。
  失败原因可能带上整段下游返回，不截断会把响应撑成一篇日志。
- 成功时 `failureMessage` 为 `null`。

**为什么不用「只有 total>0 才缓存」**：那样「上一轮正常、这一轮正常」和「从来没跑过」在缓存里长得一样，
而值班第一个要问的正是「它到底还在跑吗」。

## 5. 谁写、谁读

**只有调度写。** `OrderReconcileScheduler#runOnce()` 跑完（成功或失败）写一条；被锁跳过的不写
（那不是一轮，没有结论）。`OrderReconcilerController` 现查时**不写**——理由：缓存存在的唯一目的
是留住「告警那一轮的现场」，而告警只由调度驱动（Gauge 由调度更新）。手工点端点把现场挤掉，
正好毁掉它想保护的东西。

**端点默认读缓存。** `GET /order/reconciler` 不带参数时返回最近一轮调度记录；缓存为空（例如
`athena.order.reconcile.enabled=false` 的开发环境，定时器根本没装配）时**自动退回现查**，
并在响应里标 `source=LIVE`——行为与今天一致，只是多了一个字段说明「这是现查的」。

要现查必须显式说：`?live=true`。给了 `limit` 或 `maxId` 也视为「要现查」，但**必须同时给 `live=true`**，
否则 400。这两个参数只对现查有意义，`live=false` 却带窗口，说明调用方以为自己能筛缓存——那是另一个功能，
不该靠猜。

## 6. 端点契约

`GET /order/reconciler?live=true&limit=&maxId=`，响应 `data` 从「report」变成一层 view：

```json
{
  "code": "0",
  "message": "ok",
  "data": {
    "source": "CACHED",
    "ageMinutes": 1437,
    "round": 12,
    "success": true,
    "failureMessage": null,
    "checkedAt": "2026-12-22T02:00:03.121+08:00",
    "durationMillis": 836,
    "report": { "total": 3, "missingDeduct": [ … ], "…": "…" }
  }
}
```

| 字段 | 说明 |
| --- | --- |
| `source` | `CACHED`（读的是调度那一轮）或 `LIVE`（刚现查的） |
| `ageMinutes` | 这一轮距现在多少分钟；`LIVE` 时为 0 |
| `round` | 进程内轮次号；`LIVE` 时为 `null`（现查这一轮没有号，它不参与缓存） |
| `success` / `failureMessage` | 上一轮跑成没跑成、为什么；`CACHED` 且失败时 `report` 为 `null` |
| `report` | 成功轮的原报告，形状与今天一致 |

**缓存里是失败轮时返回 200**，不是 503：端点自己成功读到了「上一轮没跑成」这个事实。
503 留给「你现在要现查，而现查没结论」——那是两个不同的答案，混成一个会让监控把体检查成分级故障。

## 7. 容量与淘汰

固定 8 轮，不新增配置项。调度间隔 24h，8 轮 = 8 天现场，比任何一次告警的复盘窗口都长；
再大没有收益（人不会翻第九轮），做成可配则多一个「各环境不一样、复盘时说不清是哪个值」的变量。
满了淘汰最老的。

## 8. 并发

`ArrayDeque` + `synchronized`。写入频率是 24h 一次、读取是人的手速，锁不构成瓶颈，
用不着 `ConcurrentLinkedDeque` 那套计数修剪；而且 `synchronized` 能一眼看出「记录和淘汰是一步」。

调度线程与端点读并行时，读到的要么是上一轮、要么是这一轮，不会读到半条——`record` 里整体入队。

## 9. 与告警的关系：缓存不改告警语义

`athena.order.reconcile.last.mismatch` 仍然只在成功轮更新，失败轮保留上一轮的值（既有语义，不动）。
这样「查不动」时告警保持原状而不是跳成 0——跳 0 会让「真有问题但查不动」变成「已恢复」。
代价是 Gauge 有一个说不清的时刻：值大于 0，但那一轮其实没查出东西。**这就是缓存要补的那一块**：
`success=false` + `failureMessage` 一句话分开「真不一致」和「上一轮查不动」。

缓存不产生任何指标：它是解释层，不是信号源。加一个「缓存里有几轮」的 Gauge 只会让人去猜它的阈值。

## 10. 测试与验收

`OrderReconcileRoundsTest`（不起 Spring，8 例）：

1. 空缓存 `latest()` 为空；
2. 写入一轮后能原样读回，`round` 从 1 递增；
3. 容量满后淘汰最老的，保留最后 8 条且顺序不乱；
4. 失败轮 `report=null`、`failureMessage` 保留、`success=false`；
5. 超长 `failureMessage` 截到 200 字符并以 `…` 结尾；
6. 失败原因为 `null`（异常没带 message）时也不留空，写成「没有留下原因」；
7. 4 个线程各写 25 条，最终 8 条、`round` 最大那条在队尾（并发写入不丢最新、不出现半条）；
8. `snapshot()` 是从旧到新的顺序副本；`clear()` 之后为空、轮次号继续涨（只有重启才归 1）。

`OrderReconcilerControllerTest`（Mockito，6 例）：

1. 不带参数 → 读缓存，`reconciler` **一次都没调**（`verify(never())`）；
2. 缓存为空 → 退回现查，`source=LIVE`、`round=null`、`ageMinutes=0`；
3. `live=true` → 现查，不读缓存；
4. `live=false` + `limit` → 400，且不碰 `reconciler`；
5. 缓存里是失败轮 → 200、`success=false`、`report=null`、`failureMessage` 原样；
6. `ageMinutes` 按 `startedAt` 算（造一条 30 分钟前的轮次断言 30），未来时间（时钟回拨）算 0
   ——这一条测的是 `OrderReconcileView.cached(...)` 本身，控制器只是把 `now` 传进去。

`OrderReconcilerTest` 补 3 例（既有的真库测试类）：调度器跑成一轮后缓存有 1 条且 `success=true`；
跑失败后缓存有 1 条且 `success=false`、`report=null`、`failureMessage` 含「没有结论」；被锁跳过的那次
**不写**缓存（先占锁再 `runOnce()`，断言缓存仍为空）。

`OrderReconcilerIntegrationTest`：原有 3 条断言改形状（响应 `data.source=LIVE`、明细在 `data.report` 下），
再补 1 例——手工往缓存写一条，端点默认读到它、`source=CACHED`、且**一次都不往下游发请求**（`lastMethod`
仍是 `null`）。这一条是端到端的「告警现场保住了」：它证明缓存不是只在单测里生效。

变异（必须实测）：
① 端点默认改成现查（不读缓存）→ 控制器第 1 条红；
② 失败轮不写缓存 → 调度器第 2 条红；
③ 容量淘汰写成「满了不清、无限加」→ `OrderReconcileRoundsTest` 第 3 条红；
④ `live=false` + `limit` 不校验 → 控制器第 4 条红。

## 11. 不做的事

- 不落表、不加清理任务、不做按时间/按订单查历史轮次；
- 不做「多轮对比」(`?rounds=n`)：人要看趋势就看 Gauge，要看某一轮就看缓存，中间的形态没有使用场景；
- 不给缓存加 Gauge/端点/健康指示器；
- 不改库存侧 `StockReconciler`（同样的病，但它没有跨服务的 503 语义，且一次只做一件）；
- 不预热：启动不主动调库存服务，缓存空就空着；
- 不因为「缓存为空」告警——重启即空，会一直误报。

## 12. 开发记录

落地：新增 `OrderReconcileRound`（轮次记录）、`OrderReconcileRounds`（8 轮环形缓冲，
`synchronized` + `ArrayDeque`，`snapshot()` 给测试与排查看顺序）、`OrderReconcileView`（响应体，
`source`/`ageMinutes`/`round` 三个字段说清「这个答案是哪儿来的」）；改
`OrderReconcileScheduler`（构造多一个 `rounds`，成功与失败各写一条，被锁跳过的不写）、
`OrderReconcilerController`（默认读缓存、`live=true` 现查、`live=false` 带窗口 400）、
`OrderReconcileConfiguration`（`rounds` bean 无条件装配——`enabled=false` 时端点是唯一能读到
「上次跑成了没有」的地方）。

端点形状变了（`data` 从 report 变成 view），连带改了 3 条集成断言与 1 条端点单测。那不是顺手改，
是这次语义变更的一部分：旧断言读 `data.total`，现在读 `data.report.total`，并把 `source=LIVE` 一并钉住
——集成测试里定时器没装配，缓存必然空，正好覆盖「自动退回现查」那条路。

踩坑两条：

1. `Write` 工具写 Java 文件会吃掉末尾换行，checkstyle 的 `NewlineAtEndOfFile` 四个文件一起红；
   写完统一 `rstrip("\n") + "\n"`。
2. 集成测试里 `OrderReconcileRounds` 是单例 bean，缓存跨用例存活：不清的话第二条用例会读到上一条
   写的轮次、根本不去问库存，`source` 与 `lastMethod` 两条断言一起红。`@BeforeEach` 里 `rounds.clear()`。

变异（实测）：
① 端点默认不读缓存 → `readsCachedRoundByDefault` 与 `returnsFailedRoundAsIs` 红（NPE 读 `null` 的 report）；
② 失败轮不写缓存 → `schedulerRecordsFailedRound` 红（`NoSuchElementException: No value present`）；
③ 容量满了不淘汰 → `evictsOldestWhenFull` 与 `concurrentWritesKeepLatest` 红（10 / 100 条）；
④ 不校验「`live=false` 带窗口」→ `rejectsWindowWithoutLive` 红（`ApiException` 变 NPE：缓存空、
   `limit` 被静默忽略后走了现查）。

测试：`OrderReconcileRoundsTest` 8 例、`OrderReconcilerControllerTest` 6 例、`OrderReconcilerTest`
补 3 例（调度成功 / 失败 / 跳过各 1）、`OrderReconcilerIntegrationTest` 补 1 例。order 模块 62 → 80 条全绿。

