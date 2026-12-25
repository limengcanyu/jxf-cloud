# 调整凭据 ↔ 账本对账

> 第 46 件。现有五条对账看的是「库存 ↔ 账本 ↔ 扣减」，没有一条看人工调整：凭据说调过、账本里找不到那一笔，或者两边的数不一样。本件补三条，并进现有的 `GET /stock/reconciler`。

## 1. 目标

`stock_adjust`（谁在什么时候把某个商品盘成多少、为什么）与 `stock_ledger` 里 `kind='ADJUST'` 的那一行，是**同一个事务写进去的两份记录**（`StockServiceImpl.applyAdjust`：插凭据 → 置数 → 记账，任一步抛异常整体回滚）。正常情况下它们必然一一对应，且 `commodity_code` / `delta` / `balance_after` 三项全等。

不正常的情况只有三种来源：

- **手工改库**：直接 `UPDATE stock_tbl` 或删 `stock_adjust` 一行；
- **旧版本缺陷**：某个版本的写入漏了一次（历史上调整与记账不是同时写的可能性无法排除）；
- **迁移/清理脚本写错**：按时间删凭据时把窗口内的也删了。

这三种都会让「账是平的」这个结论变得可疑——因为调整是唯一能把库存数从 A 变成 B 而不留业务单据的动作，凭据丢了就没人能解释那次跳变。

三条检查：

| 检查 | 意思 | 谁该慌 |
| --- | --- | --- |
| 凭据无账 | 凭据说调过，账本里没有 `adjust-<adjustNo>` 那一笔 | 账链缺一段，后面的 `balance_after` 全都接不上 |
| 账无凭据 | 账本有一笔 `ADJUST`，凭据表里找不到 | 有人动过数、却查不到谁为什么动 |
| 配对字段不符 | 两边都在，但商品 / delta / balance_after 有一样不一样 | 有一边被人改过，且改得不一致 |

## 2. 现状

表（`docs/sql/stock.sql`）：

- `stock_adjust`：`adjust_no` 唯一、`commodity_code`、`target_count`、`delta`、`balance_before`、`balance_after`、`reason`、`operator`、`created_at`；
- `stock_ledger`：`kind` ∈ {IN, OUT, ADJUST}，`ref_no` 里调整用 `adjust-<adjustNo>`（`StockLedger.ADJUST_PREFIX`），`uk_kind_ref (kind, ref_no)` 保证一个调整只有一行账。

归档窗口**故意不一样**（`application.yml`）：

- `athena.stock.ledger-archive.retention` = **180d**，且每个商品恒留最后一行；
- `athena.stock.adjust-archive.retention` = **365d**，注释写得很清楚：账本旧行被删之后，凭据是唯一能解释「那天为什么动过数」的东西。

## 3. 关键约束：凭据比账本活得久

180 天到 365 天之间的调整凭据，它的账本行**已经被归档删掉了**——这是设计如此，不是缺陷。所以「凭据无账」这条**不能全量查**，否则每天固定报一批假警，值班很快就会把它当噪音忽略掉，真正的漏账反而被埋掉。

下界取什么？三个选项：

| 方案 | 问题 |
| --- | --- |
| 硬编码 180 天 | 配置一改就对不上；且 `retention` 是环境变量，线上可能是 90d |
| 读 `StockLedgerArchiveProperties.retention` | 对账组件要多依赖一个归档组件的配置，两处口径靠人记着同步 |
| **账本自身最早一行的 `created_at`** | 自适应：归档只删旧行、不改时间，删完这个下界自然往后走；不必读任何配置 |

选第三个。它的语义也最直白：**账本覆盖到哪儿，就只对账到哪儿**。比这个下界更早的凭据，账本已经归档，无从核对。

由此还有一个**刻意的边界行为**：账本被清空时（`MIN(created_at)` 是 `NULL`），这条检查**一条都不报**。SQL 里 `a.created_at >= NULL` 求值为 `NULL`，`WHERE` 不成立，天然如此——不要在实现里「贴心」地写成 `w IS NULL OR a.created_at >= w.ledger_from`。账本一行都没有的时候，报「所有凭据都没账」会造成比漏报更大的伤害：那说明账本表被清过，该看的是别的检查（有账没货、从未记账）。

## 4. 三条检查的口径

### 4.1 凭据无账

```sql
SELECT a.adjust_no, a.commodity_code, a.delta, a.created_at
FROM stock_adjust a
JOIN (SELECT MIN(created_at) AS ledger_from FROM stock_ledger) w
WHERE a.created_at >= w.ledger_from
  AND NOT EXISTS (SELECT 1 FROM stock_ledger l
                  WHERE l.kind = 'ADJUST'
                    AND l.ref_no = CONCAT('adjust-', a.adjust_no))
ORDER BY a.id
LIMIT ?
```

`JOIN` 子查询而不是 `WHERE a.created_at >= (SELECT MIN(...))`：写法等价，但 `JOIN` 后下界是一个可见的列，`EXPLAIN` 与文档读起来都更清楚。

### 4.2 账无凭据

```sql
SELECT l.ref_no, l.commodity_code, l.id, l.created_at
FROM stock_ledger l
WHERE l.kind = 'ADJUST'
  AND NOT EXISTS (SELECT 1 FROM stock_adjust a
                  WHERE CONCAT('adjust-', a.adjust_no) = l.ref_no)
ORDER BY l.id
LIMIT ?
```

这条**不设下界**，理由：凭据窗口（365d）比账本（180d）长，账本行还在的时候凭据必然还在。反过来说，如果有人把 `adjust-archive.retention` 调到比 `ledger-archive.retention` 短，这条就会开始误报——那是配置错误，不是对账缺陷，文档里写清楚，代码不猜。

顺带一个已知的口径空隙：`ref_no` 里不带 `adjust-` 前缀的 `ADJUST` 行（手工插入、或将来换了前缀规则）也会被这条报成「账无凭据」。这是**有意的**——`ADJUST` 只可能来自人工调整，前缀不符意味着那一行来路不明，正该报出来。

### 4.3 配对字段不符

```sql
SELECT a.adjust_no,
       a.commodity_code  AS adjust_commodity,
       l.commodity_code  AS ledger_commodity,
       a.delta           AS adjust_delta,
       l.delta           AS ledger_delta,
       a.balance_after   AS adjust_balance,
       l.balance_after   AS ledger_balance
FROM stock_adjust a
JOIN stock_ledger l
  ON l.kind = 'ADJUST'
 AND l.ref_no = CONCAT('adjust-', a.adjust_no)
WHERE a.commodity_code <> l.commodity_code
   OR a.delta <> l.delta
   OR a.balance_after <> l.balance_after
ORDER BY a.id
LIMIT ?
```

三项全比。不比 `balance_before`：账本里没有这一列，它不是两边都有的字段。不比 `created_at`：同一事务写入，但毫秒精度与列默认值都可能差一档，比它只会制造噪音。

`JOIN` 不上就不在这一栏——缺行是 4.1 / 4.2 的事，两栏互斥。

## 5. 报告与端点

`StockReconcileReport` 加三个字段，`total` 计入：

- `adjustsWithoutLedger`：`List<AdjustWithoutLedger>`，每条带 `adjustNo` / `commodityCode` / `delta` / `createdAt`；
- `orphanAdjustLedger`：`List<OrphanAdjustLedger>`，每条带 `refNo` / `commodityCode` / `ledgerId` / `createdAt`；
- `adjustMismatches`：`List<AdjustMismatch>`，带 `adjustNo` 与两侧的商品 / delta / balance_after。

**不新增端点**：并进现有 `GET /stock/reconciler`（`report` 里多三块）。理由：值班查「库存为什么不平」只会按一个键，分散成两个端点就得先知道是调整的问题才去查第二个；而且端点数量一涨，`TESTING.md` 与 `runbook.md` 里的数字都要跟着动，收益不成比例。

**不加新指标**：`athena.stock.reconcile.mismatch` 与 `athena.stock.reconcile.last.mismatch` 已经把总数算进去了，`AthenaStockReconcileMismatch` 告警照旧。给每一类单开指标会把「这个服务账不平」拆成六条 series，看板反而看不清。

## 6. 为什么不自动修

与 `docs/design/stock-ledger.md` 第 9 节同一条理由，这里更硬：补一笔 `ADJUST` 账需要人决定 `delta` 与 `balance_after`，而这个决定本身就是在改库存数。自动补等于让对账器自己写库存，出了事没人能说清是谁改的。

## 7. 明确不做

- 不做「凭据 ↔ 账本」全字段比对框架（只比三个业务字段）；
- 不落表、不加缓存、不加新端点；
- 不动两个归档窗口（窗口差是设计，不是缺陷）；
- 不在 `GET /stock/reconciler` 之外再开一个「只看调整」的入口；
- 不让对账器删除任何凭据或账本行（只报）。

## 8. 测试计划

单测（`StockReconcilerTest`，Mockito 版仓储）：三条新查询各被调用一次、截断上限透传、`total` 把三块算进去。

真库（`StockReconcilerIntegrationTest`，`mysql:8.4` + `docs/sql/stock.sql`）：

1. 正常库零误报：一次调整（凭据 + 账本齐全）→ 三块全空；
2. 凭据无账：删掉账本那一行 → 只进 `adjustsWithoutLedger`，`delta` 对得上；
3. 凭据无账的窗口边界：**造一条 200 天前的调整**（凭据 + 账本都在）、再删掉它的账本行、并把账本最早一行的时间设成 190 天前 → **不报**（账本已归档）；
4. 账无凭据：删掉凭据 → 只进 `orphanAdjustLedger`，`refNo` 带 `adjust-` 前缀、`ledgerId` 指得到；
5. 配对字段不符：把账本的 `delta` 改掉 → 只进 `adjustMismatches`，两侧数字都带出来；改商品、改 `balance_after` 各一条；
6. 前缀不符的 `ADJUST` 行 → 进 `orphanAdjustLedger`（口径空隙钉住）；
7. 账本为空时不报「所有凭据都没账」（`MIN` 为 `NULL` 的行为钉住）。

反向变异（每条都必须单点红）：

- A：4.1 的 `NOT EXISTS` 改成 `EXISTS` → 用例 1、2 红；
- B：去掉 4.1 的下界 → 用例 3 红；
- C：4.3 的 `OR` 链删一项（不比 `balance_after`）→ 用例 5 的第三条红；
- D：`total` 不加三块 → 截断与总数用例红。

### 8.1 实测（2026-12-25，`mysql:8.4` Testcontainers）

| 用例类 | 条数 | 结果 |
| --- | --- | --- |
| `StockReconcilerTest`（Mockito 仓储） | 9 | `Failures: 0, Errors: 0` |
| `StockReconcilerIntegrationTest`（真库） | 17 | `Failures: 0, Errors: 0` |

四条反向变异全部单点被杀，而且**每条都多杀了一条**，说明用例不是照着实现反写的：

| 变异 | 改法 | 红的用例（实际输出） |
| --- | --- | --- |
| A | 4.1 `NOT EXISTS` → `EXISTS` | `adjustWrittenByServiceReportsNothing`（`expected: <0> but was: <1>`：正常调整被自己的对账报出来）、`findsAdjustWithoutLedger`（`1→0`）、`ignoresAdjustsOlderThanLedgerCoverage`（`1→0`） |
| B | 4.1 下界 `a.created_at >= w.ledger_from` → `1 = 1` | `ignoresAdjustsOlderThanLedgerCoverage`（`1→2`：窗口外的老凭据被报成漏账）、`reportsNothingWhenLedgerIsEmpty`（账本空时退化成「所有凭据都没账」，正是 §4.1 刻意禁止的那种报法） |
| C | 4.3 `OR` 链删掉 `a.balance_after <> l.balance_after` | `findsAdjustMismatches`（`3→2`：余额不符那条漏报） |
| D | `total` 不加三块 | `countsAdjustFindingsInTotal`（`3→0`：三类都有问题，报告却说「平」） |

B 多杀一条尤其值得记：它证明「账本空 → 一条都不报」这个看起来像漏报的边界，是被一条独立的用例钉住的，而不是碰巧顺带。

## 9. 验收

- `mvn -o -pl :athena-stock-service test`：现基线 152 条 → 预计 162 条左右，全绿；
- 反向变异 A / B / C / D 各跑一次，确认红的是预期那几条；
- `spotless:check` 通过；`python3 scripts/check_doc_numbers.py --root .` 输出 `[docs] OK`（端点仍是 8 个，数字不变）；
- 更新 `docs/design/stock-ledger.md` 第 5 节（五条 → 八条）与 `docs/runbook.md` 里对账端点的说明；
- 清 Testcontainers 容器后提交、推送，核查 CI。
