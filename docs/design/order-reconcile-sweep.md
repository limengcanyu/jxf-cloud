# 对账别只盯最新那几百笔（订单侧扫全表）

## 1. 目标

让定时履约对账**一圈把表里的订单都看过一遍**，而不是每轮都重新看最新那 500 笔。

现在的事实：`OrderReconcileScheduler.runOnce()` 调 `reconciler.reconcileOnce(limit, null)`，`maxId` 传 `null`
就到 `repository.findMaxId()`，取数语句是 `WHERE id <= ? ORDER BY id DESC LIMIT ?`。也就是**每 24 小时把
最新的 500 笔再看一遍**，一年前的单从上线那天起就没被对过。

这件事不会当场出事，它的坏处是「对账看起来很健康」：`total=0` 只说明最新 500 笔没问题。某天发现三个月前
有一批单没扣库存，回头只能怪当时的告警没响——**告警没响不是因为没问题，是因为没看**。

## 2. 现场

| 表里单量 | 每轮看 | 一轮覆盖 | 结论 |
| --- | --- | --- | --- |
| 300 笔 | 500 | 100% | 现在也够用 |
| 700 笔 | 500 | 71% | 最老的 200 笔永远轮不到 |
| 10 万笔 | 500 | 0.5% | 等于没对 |

端点现查（`GET /order/reconciler?limit=&maxId=`）不受影响：那是人指哪打哪，`limit`/`maxId` 本来就是要能覆盖的。

## 3. 做法：游标往旧推进，扫到底再回来

定时轮次带一个**游标**（内存里的 `maxId`）：

```
开局: cursor = null                     # null 表示「从最新开始」
每轮:
  upper  = cursor != null ? cursor : findMaxId()
  report = reconcileOnce(limit, upper)   # 取数仍是 id <= upper ORDER BY id DESC LIMIT limit
  if report.scanned == 0 or report.fromId == null:
        cursor = null                    # 空表 / 已扫到表头 → 下一轮回到最新
  else if report.scanned < limit:
        cursor = null                    # 这一页没扫满 → 到表头了，下一轮回到最新
  else:
        cursor = report.fromId - 1        # 下一轮从这一页最老那笔的上一号接着往旧扫
```

`report` 里已经有 `fromId`/`toId`/`scanned`（当初为了让人看懂「这一轮看的是哪段」加的），游标直接用它，
不需要新查询。

**为什么从新往旧**：最新的单最可能出问题（刚扣的库存还没对过），也最可能是值班此刻关心的；老单即使有账，
三个月后再修也已经发完货了。所以每一圈都从最新开始，越旧越晚被看到——这比「从头顺扫、永远在补历史」有用。

**为什么扫到底要回卷**：订单表一直在长。不回卷就会永远停在某个老区间，新单反而没人看。回卷发生在
「这一页没扫满」或「一行都没扫到」的时候，两个条件都意味着 `id <= upper` 已经没有更多行。

**失败轮与跳过轮都不动游标**：失败轮没有结论（库存查不动时整轮 503），跳过轮是并发撞车没跑。这两种情况下
游标前进等于「把一整页订单跳过一整圈」——恰恰是最不该发生的事。

## 4. 一圈要多久，怎么让它可见

一圈的轮数 = `ceil(表行数 / limit)`，一圈的墙钟时间 = 轮数 × `interval`。默认 `limit=500`、`interval=24h`
时，一天只能推进 500 笔——**这仍然覆盖不了上量后的表**，必须承认这一点：

- 单量上来后要把 `interval` 调小（例如 10 分钟）或把 `limit` 调大（上限仍是 2000，因为库存侧单批 200）；
- 一圈没转完时，端点上要能看出来「现在扫到哪了」。

所以端点读缓存的那份视图加一个字段 `sweepFromId`：**下一轮从哪个 id 往下扫，`null` 表示下一轮从最新开始**。
配合已有的 `nextRunAt`，值班能自己算「这一圈还要多久」。不加新指标、不加新告警：游标是调度内部状态，
它「转得慢」不会伤到任何线上请求，为此加一条告警只会制造噪音。

每轮打一行 INFO 日志：扫的区间（`fromId`~`toId`）、扫了多少笔、发现多少不一致、下次从哪开始；回卷那轮
额外说一句「一圈扫完，下一轮回到最新」。日志是给「想确认它真的在走」的人看的，端点读数一分钟刷新一次就够。

## 5. 边界

- **重启从最新开始**：游标在内存里，与轮次缓存、`lastDeleted` 一样重启即空。理由相同——为这一点状态落表
  就要考虑清理与并发写，而它丢了的代价只是「这一圈重头再扫一遍」；
- **扫的过程中新单进来**：新单 id 更大，落在本轮 `upper` 之上，本轮看不到；下一圈回到最新时自然覆盖；
- **归档/删除不影响游标**：取数是 `id <= upper`，行被删掉只会让某一页变短，从而触发回卷，不会让游标卡死；
- **`limit` 越界仍按老规矩夹**：`reconcileOnce` 内部已 `Math.max(1, Math.min(limit, MAX_LIMIT))`，游标不改变这一点；
- **不做「一条 SQL 扫整表」**：一次把十万笔订单读进内存再批量问库存，等于把对账变成 OOM 现场。分页是硬约束。

## 6. 谁读谁写

| 位置 | 变化 |
| --- | --- |
| `OrderReconcileScheduler` | 新增 `AtomicInteger sweepCursor`；`runOnce()` 用它当 `maxId`，成功后按第 3 节规则推进/回卷；`sweepFromId()` 读数 |
| `OrderReconciler` | 不变（`reconcileOnce(limit, maxId)` 本来就能带 `maxId`） |
| `OrderReconcilerController` / `OrderReconcileView` | 视图加 `sweepFromId`（只加在读缓存那份上；现查那份不掺调度状态） |
| `OrderReconcileScheduler` 的 `RunResult` | 不变（回卷与否只进日志） |

## 7. 看得见吗

- 端点：`sweepFromId` + 已有的 `nextRunAt`；
- 日志：每轮一行，回卷那轮多一句；
- 不加 Counter、不加 Gauge、不加告警：这块出问题时受伤的是「对账覆盖率」，不是线上请求；把它做成告警只会
  在单量大的集群上长期亮着，最后被静默掉。

## 8. 测试与验收

`OrderReconcilerTest` / 新增 `OrderReconcileSweepTest`（都不起 Spring，mock 仓储与 reconciler）：

1. **游标从最新开始，随后往旧推进**：第一轮 `maxId=null`（走 `findMaxId`），扫满 500 笔后下一轮 `maxId=fromId-1`；
2. **没扫满就回卷**：这一页只有 120 笔 → 下一轮 `maxId=null`；
3. **空表回卷**：`findMaxId` 返回 `null` → 报告 `scanned=0`，`sweepFromId` 仍是 `null`；
4. **失败轮不动游标**：先跑到游标 900，再让 `reconcileOnce` 抛异常 → `sweepFromId` 仍是 900；
5. **跳过轮不动游标**：另一线程持锁时 `runOnce()` 返回 `skipped`，游标不变；
6. **端点现查不受影响**：`GET /order/reconciler?maxId=123&limit=10` 仍把这两个值原样传给 reconciler，
   且不改 `sweepFromId`（现查不是一圈）。

变异（必须实测）：

① 成功后一律把游标置空（等于没扫）→ 第 1 条红；
② 失败轮也推进游标 → 第 4 条红；
③ 回卷条件写成 `scanned < 0`（永不回卷）→ 第 2 条红。

## 9. 不做的事

- 不改端点现查的语义（`limit`/`maxId` 仍是人指哪打哪）；
- 不把游标落表、不做多副本协调（多副本各扫各的区间会重复，但重复只是浪费请求，不会出错）；
- 不加「覆盖率」指标与告警，不按单量自适应调 `limit`；
- 不改库存侧 `/stock/deduct/query` 的 200 上限，也不并行打库存服务（对账不该抢业务流量）；
- 不动库存侧对账与两侧的归档。

## 10. 开发记录

落地：新增 `OrderReconcileSweep`（`AtomicReference<Integer>` 游标 + `advance(report, pageSize)`），作为
**始终装配**的 bean（`OrderReconcileConfiguration#orderReconcileSweep`）——定时器与端点必须共用同一个实例，
否则端点报的 `sweepFromId` 与调度真正用的游标是两份东西。`OrderReconcileScheduler.runOnce()` 把它当
`maxId` 传给 `reconcileOnce`，成功轮后 `advance`；`OrderReconcileView` 加 `sweepFromId`，只在
`cached(round, now, sweepFromId)` 里填，`live(...)` 恒为 `null`。两个类都保留旧构造（调度器的 4 参、
控制器的 2 参）并退化成「没有游标 / 不报游标」，既有测试因此一行没改。

与设计的两处偏差：

1. **`advance` 多一条 `next <= 0` 的保护**：报告 `fromId=1` 且扫满一页时，`fromId-1` 是 0，`id <= 0` 虽然
   查不出东西但游标会卡在 0 上、每轮都白跑一次；改成直接回卷。
2. **控制器需要 `@Autowired`**：加了第二个构造之后，`@RestController` 有两个构造、Spring 不知道选哪个，
   集成测试里报 `No default constructor found`。设计里没预见到这一点——**凡给 `@Component`/`@RestController`
   加构造重载，必须显式标 `@Autowired`**，否则只有单测（`new` 出来的）会绿，集成测试才红。

坑一条（老坑重现）：整模块跑的时候 `OrderReconcilerIntegrationTest` 4 例全红，报
`Failed to obtain JDBC Connection`，单跑这一类 4 例全绿——同机器上并行着别的容器，MySQL 起来慢。结论不变：
**先怀疑容器，再怀疑代码**。

测试：新增 `OrderReconcileSweepTest` 7 例（推进到 `fromId-1`、不满一页回卷、空页回卷、扫到 id=1 回卷、
调度器把游标当 `maxId` 传下去且两轮后回卷、失败轮不动游标、被锁跳过不动游标），`OrderReconcilerControllerTest`
6 → 7 例（缓存视图带游标、现查不带）。order 模块 81 → 88 条全绿。三条变异实测有效：
① 游标一律置空 → 4 例红；② 失败轮也推进游标（拿上一页的报告硬推）→ `failureRoundKeepsCursor` 红
（`expected: <999> but was: <498>`）；③ 回卷条件写成 `scanned < 0` → `schedulerPassesCursorToReconciler` 红。

注意变异②第一版没被抓住：合成报告用 `fromId=1000`，推出来的下一轮游标恰好还是 999，与期望相同。
**变异用的假数据必须与断言值错开**，否则等于没变异。

