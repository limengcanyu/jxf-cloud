# 库存对账结论也留在内存里

## 1. 目标

`GET /stock/reconciler` 每次现查，而库存对账的四条结论里有三条是**时点判断、错过就没有**。
把每轮结论留在进程内存，让 `AthenaStockReconcileMismatch` 响了之后还能翻回那一轮看到 `commodityCode` 与账本行 `id`。

## 2. 库存侧的现场为什么会溜走

订单侧的问题是「窗口滑走」（`id <= maxId` 一页 500）。库存侧不同，它扫全表，问题在于**结论所依赖的证据会被别的东西改掉或删掉**：

| 三条检查 | 依赖什么 | 什么时候自己就「好了」 |
| --- | --- | --- |
| 账实不符 | 当前 `stock_tbl.count` vs 每个商品账本末笔的快照 | 有人改了库存（补货、手工修数）——改对了就查不出来，改错了换一种说法 |
| 账链断裂 | 某一行 `balance_after` 与「上一笔 + 本笔变动」 | **账本归档把它删了**：180 天窗口一过，断点那行被清掉，链条看起来又连续了 |
| 扣减无账 | `stock_deduct` 在开账时间之后没有 `OUT` | 有人事后 `INSERT` 一条账（补账），或扣减记录被幂等表归档删掉 |
| 从未记账 | 有库存、账本一行都没有 | 该商品第一次扣减写入 `OUT` 之后自然消失 |

第二条是库存侧特有的：**告警的证据本身会被归档任务删掉**。归档每个商品恒留末笔（见 [账本保留与归档](stock-ledger-retention.md)），
断在中间的那一行不保。值班第二天来 `curl` 一次，可能什么都看不到了——不是修好了，是证据没了。

第三条同理：`stock_deduct` 有幂等归档，窗口一过扣减记录消失，「扣减无账」这一栏自动清零。

## 3. 与订单侧同构，但三处不一样

同一套形态（`Round` 记录 + 有界环形缓存 + `View` 响应 + `live=true` 现查），值班读两个端点不用切换脑子。但三处必须不同：

| | 订单侧 | 库存侧 |
| --- | --- | --- |
| 失败从哪来 | **下游**：Feign 降级、非 0、超时，整轮判失败抛 503 | 只有本库：表没建、连不上、SQL 错。没有 503 语义 |
| 失败有没有别的痕迹 | 有 `athena.order.reconcile.failed` Counter 与 `AthenaOrderReconcileFailed` 告警 | **没有**：只有一行 ERROR 日志。缓存里的失败轮是唯一的「上一轮没跑成」 |
| 入参 | `limit` / `maxId`（键集分页） | 无参数，扫全表 |

第二行让这件事在库存侧更有价值，第一行让端点更简单：**没有「现查没结论」需要和「读缓存里是失败轮」区分**——库存侧现查失败就是数据库那点事，
直接抛异常（500/503 由现有 `ApiException` 决定），缓存里的失败轮则照常回 200 + `success=false`。

## 4. 缓存记的是轮次

与订单侧同一个形状，字段语义一致：

```java
public record StockReconcileRound(int round, ZonedDateTime startedAt, long durationMillis,
                                  boolean success, String failureMessage, StockReconcileReport report) {
}
```

- `round` 进程内递增，重启归 1；
- `success=false` 时 `report=null`、`failureMessage` 截断 200 字符（尾部 `…`）；
- 失败原因可能是 `Table 'seata_stock.stock_ledger' doesn't exist` 这类，正好是排查要的第一句话。

## 5. 谁写、谁读

**只有调度写。** `StockReconcileScheduler` 每跑完一轮（成功或失败）记一条，被锁跳过的不记。

**端点默认读缓存。** `GET /stock/reconciler` 不带参数回最近一轮调度记录；缓存空（`enabled=false` 的开发环境，定时器没装配）
自动退回现查并标 `source=LIVE`——行为与今天一致，多一个字段说明来源。要现查加 `?live=true`。

**没有窗口参数，所以没有「`live=false` 带窗口」那条 400**：库存对账不接受分页参数，请求里出现 `limit`/`maxId` 一律不进方法签名，
Spring 会忽略未声明的查询参数——这是既有行为，不额外校验（不为一个不存在的功能加错误分支）。

## 6. 端点契约

`GET /stock/reconciler?live=true`，`data` 从 report 变成 view，字段与订单侧逐一对应：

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
    "report": { "total": 1, "brokenLinks": [ { "commodityCode": "p1", "id": 41, "…": "…" } ] }
  }
}
```

`source` / `ageMinutes` / `round` / `success` / `failureMessage` / `report` 的含义与 [对账结论留在内存里](reconcile-last-round.md) 第 6 节完全一致。
两个端点同名字段同义，值班不用记两套。

## 7. 顺手加一把锁：并发全表扫描

库存对账是**四次全表扫描**（账实、账链、扣减无账、从未记账），而现在调度线程与端点可以同时跑：
定时器 24h 一轮、值班点一次端点，撞上的概率不高，但撞上就是八条全表 SQL 并发打同一个库，
而且两次结果会互相覆盖 `last.mismatch` 与累计 Counter（诊断时看到的数是两次混杂的）。

引入缓存这一件里顺手对齐订单侧的 `ReentrantLock.tryLock()`：有一轮在跑时另一侧拿到 `skipped=true`、直接返回、不排队、不写缓存。
端点现查被跳过时——**返回缓存里那一轮并标 `source=CACHED`**，而不是报错：值班要的是「现在有没有不一致」，
手边刚跑（或正在跑）的那一轮足够回答，为一次并发点两次把请求打红没有意义。

## 8. 容量与淘汰

固定 8 轮（24h 间隔 = 8 天），满了淘汰最老，不做配置项。理由同订单侧：调大没有收益、调小会让「几天」变成各环境不一样的说法。

## 9. 与告警的关系

`athena.stock.reconcile.last.mismatch` 只在成功轮更新，失败轮保留上一轮的值——既有语义不动。可惜库存侧**连失败计数都没有**，
所以「Gauge 大于 0 但那一轮其实没查成」这件事，在库存侧只能靠缓存的 `success=false` + `failureMessage` 说清。

本次**不新增** `athena.stock.reconcile.failed` 指标、也不新增 `AthenaStockReconcileFailed` 告警：加指标就要定阈值与 `for`，
那是另一件事（而且库存失败几乎只有「表没建/库连不上」，`[k8s]` 与探针已经会红）。缓存先把它说清楚，够用。

runbook 的两处处置步骤要跟着改：`AthenaStockReconcileMismatch` 的「第一眼看」从「curl 端点」改成「先读缓存，它给的是告警那一轮」，
并把「账本归档会删掉断点那行」写进「不要做/注意」（否则人会以为「第二天看不到就是修好了」）。

## 10. 测试与验收

`StockReconcileRoundsTest`（不起 Spring，8 例）——与订单侧同构：空、读回与递增、满 8 淘汰、
失败轮只留原因、超长截断、原因为 `null` 写成「没有留下原因」、4 线程各 25 条、`clear()` 后轮次号继续涨。

`StockReconcilerControllerTest`（Mockito + 真的执行器，6 例）：
1. 不带参数 → 读缓存，`reconciler` 一次都不调；
2. 缓存空 → 退回现查，`source=LIVE`、`round=null`、`ageMinutes=0`；
3. `live=true` → 有缓存也现查；
4. 缓存里是失败轮 → 200、`success=false`、`report=null`、`failureMessage` 原样；
5. **现查被锁跳过 → 回缓存那一轮并标 `CACHED`**（第 7 节那条，单独一条钉住，别让它退化成 500）；
6. 现查被锁跳过且缓存还空 → 503（不能说「一切正常」，也没有可回的轮次）。

`StockReconcilerTest`（既有，不起 Spring，5 例 → 7 例）补 2 例：调度跑成一轮缓存有 1 条 `success=true`；
跑失败（把表 drop 掉或换一个不存在的库）缓存有 1 条 `success=false` 且 `failureMessage` 非空；被锁跳过不写缓存。
既有 5 例里凡是用无参构造/旧签名的地方一起改。

`StockReconcilerIntegrationTest`（既有 8 例 → 9 例）：断言形状改成 `data.report.*` 并钉住 `data.source=LIVE`；
补 1 例——手工写一条缓存后端点读它、`source=CACHED`。

变异（必须实测）：
① 端点默认不读缓存 → 控制器第 1 条红；
② 失败轮不写缓存 → `StockReconcilerTest` 调度失败那条红；
③ 容量满了不淘汰 → `StockReconcileRoundsTest` 淘汰那条红；
④ 现查被跳过时直接抛错（不回缓存）→ 控制器第 5 条红。

## 11. 不做的事

- 不抽公共组件（把「轮次缓存」提到 `athena-common`）：两边轮次语义一样但触发与失败语义不同，抽出来要泛型 + 两套失败处理，
  收益不抵复杂度；同构的代码比共享的抽象更好读。
- 不改库存对账的四条 SQL、不加检查项；
- 不落表、不做多轮对比、不加指标/健康指示器、不预热、不因为缓存为空告警；
- 不动订单侧（已做完）。

## 12. 开发记录

落地清单：

- 新增 `StockReconcileRound`、`StockReconcileRounds`（`CAPACITY=8`、`MAX_FAILURE_MESSAGE=200`、`record`/`recordFailure`/`latest`/`size`/`snapshot`/`clear`）、`StockReconcileView`（`SOURCE_CACHED`/`SOURCE_LIVE`、`cached(round, now)`/`live(report, durationMillis)`）。
- 新增 `StockReconcileRunner`：把「加锁 + 跑 + 是否写缓存」收在一处，`runScheduled()`（失败吞掉并记一条失败轮）、`runLive()`（异常原样抛）、`inFlight()`、`RunResult`。
- `StockReconcileScheduler` 瘦成只管「什么时候跑」，持 `StockReconcileRunner`；`interval<=0` 校验留在它这里。
- `StockReconcilerController` 改成 `reconciler(Boolean live)`：默认读缓存，缓存空退回现查，`live=true` 现查；现查被锁跳过 → 回缓存标 `CACHED`，缓存也空 → 503。
- `StockReconcileConfiguration` 多两个 `@Bean`：`StockReconcileRounds`、`StockReconcileRunner`，两者**不受 `enabled` 控制**——锁要在定时器关着时也存在，否则端点与定时器没有共同的串行点。这是与订单侧唯一的结构性差异（订单侧的锁在 scheduler 里，`enabled=false` 时端点现查其实不经过锁）。

与设计的偏差：

- 设计第 10 节原本写控制器 5 例、「锁也空」的情形没单列，落地时拆成 6 例（第 6 条钉 503），`StockReconcilerTest` 原写 5 → 8 例，实际补 2 条够用（成功轮、跳过不写；失败轮那条把既有的 `survivesFailure` 改断言即可）。
- 端点现查被跳过且缓存为空的语义设计里没写，落地定为 **503 + 「另一轮库存对账正在跑，还没有可读的结论」**：不排队的另一面就是「这时没有答案」，比返回一份空报告诚实。

两个坑：

- **`ReentrantLock` 可重入**：测试里想在「同一线程」构造「另一轮正在跑」是无效的——先 `lock()` 再 `tryLock()` 会直接拿到锁，断言全绿但什么都没测到。必须在另一个线程持锁，用 `CountDownLatch` 等它就位。
- `checkstyle` 的 `SimplifyBooleanExpression` 会挡住 `if (false && …)` 这种变异手法，改语义时得换成「改变返回内容」而不是「短路条件」。

四条变异实测有效（见 TESTING.md 同名段）。stock 模块 86 → 103 条全绿。
