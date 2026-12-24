# 有账没货：账本还在、商品行没了

## 1. 目标

库存对账现有四条检查，全部从 `stock_tbl` 出发或围绕 `stock_ledger` 之间的连续性与扣减配对。
有一条缝一直空着：**账本里记得清清楚楚，`stock_tbl` 里却查不到这个商品**。四条检查一条都报不出来——
账实、账链是账本内部的事，扣减无账从 `stock_deduct` 出发，从未记账从 `stock_tbl` 出发。

`StockReconcileRepository#findBalanceMismatches` 的注释里写着「看不到『商品行被删了、账本还在』——那属已知
盲区」，并行补一句「记在设计文档第 9 节」——而第 9 节现在是「不做的事」，这句引用早就指偏了。这件把盲区补上，
顺带把那句注释改成指到本文件。

## 2. 现场

```sql
-- 账本里有这件商品的两笔
INSERT INTO stock_ledger (commodity_code, kind, delta, balance_after, ref_no, created_at)
VALUES ('SKU-GONE', 'IN', 10, 10, 'OPEN-1', NOW()), ('SKU-GONE', 'OUT', 3, 7, 'D-9', NOW());
-- stock_tbl 里没有它
DELETE FROM stock_tbl WHERE commodity_code = 'SKU-GONE';

-- 四条检查的结果：
SELECT COUNT(*) FROM stock_tbl s JOIN (...) l ON l.commodity_code = s.commodity_code WHERE s.count <> l.balance_after;
-- 0：商品行都不在了，JOIN 不上
-- 账链：SKU-GONE 自己的链是连续的（10 → 7）
-- 扣减无账：D-9 有对应的 OUT 账
-- 从未记账：从 stock_tbl 出发，它根本不在
```

对账全绿，可这件商品的账还在一笔笔往上涨——它可能是被误删的，也可能是删了商品忘了清账。

## 3. 口径

新增第五条查询，**按商品聚合成一行**：

```sql
SELECT l.commodity_code AS commodity_code,
       COUNT(*)         AS ledger_rows,
       MAX(l.id)        AS last_id
FROM stock_ledger l
WHERE NOT EXISTS (SELECT 1 FROM stock_tbl s WHERE s.commodity_code = l.commodity_code)
GROUP BY l.commodity_code
ORDER BY l.commodity_code
LIMIT ?
```

报告加一个字段：

| 字段 | 含义 |
| --- | --- |
| `orphanLedger` | 有账本、没商品行的商品，一项一个商品：`commodityCode`、`ledgerRows`（账本行数）、`lastId`（最新那笔的 id） |

`total` 从「四类之和」变成「五类之和」——`athena.stock.reconcile.last.mismatch` 与
`AthenaStockReconcileMismatch` 的读数会随之变大，这是有意的：它本来就是「这一轮发现多少处不对」，
多一类就该算进去。日志里那句「账实 N 条，账链 N 条，扣减无账 N 条，从未记账 N 条」补一项「有账无货 N 条」。

## 4. 为什么按商品聚合成一行

逐笔列出（每个账本行一条）在数据真出问题时会把端点撑爆：一个被删的商品可能留着几万笔账，
`max-mismatch` 截到 20 条也只是把同一个商品重复报 20 遍，信息量为零。

值班拿到 `commodityCode` 之后要做的判断只有两个：这件商品是不是真该删（→ 把账本也清掉），
还是误删（→ 把商品行与余额补回来）。两种都不需要逐笔明细，**给行数与最新 id 就够定位**
（`lastId` 用来确认「账本停在哪一笔」，也是手工核对时的入口）。

## 5. 边界

- **归档不会造出这种行**：`StockLedgerArchiver` 删的是账本行，不动 `stock_tbl`；反过来也没有任何代码路径会
  删商品行。所以这条一旦报出来，基本就是有人手工改过库——这正是要报的原因。
- **不与「从未记账」重复**：那条是「有商品行、没账本」，这条是「有账本、没商品行」，两个方向互斥。
- **不自动补账、不自动建商品行**：与其余四条同一条理由（`stock-ledger.md` 第 9 节）——不知道账本对还是
  商品行对，自动补会把人工调整抹掉。
- **上限照旧用 `max-mismatch`**：超出的下一轮还能查出来；按商品聚合之后，这个上限覆盖的商品数比逐笔多得多。
- **账本为空时它恒空**：`NOT EXISTS` 以 `stock_ledger` 为主表，没有账本就没有行可报。

## 6. 谁读谁写

| 位置 | 变化 |
| --- | --- |
| `StockReconcileRepository` | 加 `findOrphanLedger(int limit)`；顺手把 `findBalanceMismatches` 注释里那句「第 9 节」改成指到本文件 |
| `StockReconcileReport` | 加 `List<OrphanLedger> orphanLedger` 与内部 record `OrphanLedger(commodityCode, ledgerRows, lastId)`；`total` 口径变五类 |
| `StockReconciler` | 第五次查询、逐项 `log.error`、合计与那句汇总日志 |
| 端点与视图 | 不改结构：`GET /stock/reconciler` 回的就是整份报告，新字段自然带出 |

`StockReconcileReport` 的构造点全仓只有 5 处（1 个生产 + 4 处测试助手），一并改；不加「旧参数个数的兼容构造」——
报告是个 record，留一个隐式补空列表的重载只会让人以为那一类检查可以关掉。

## 7. 看得见吗

不加新指标、不加新告警：

- 它已经计入 `total`，现有计数器与告警自然覆盖；
- 单独加一个 `athena.stock.reconcile.orphan` 会增加一条要维护的指标，而「有没有这类问题」看报告就够——
  它不像账实不符那样需要按商品追（这里一个商品就是一处，通常个位数）。

日志由 `log.error` 报一行一个商品。

## 8. 测试与验收

`StockReconcilerIntegrationTest`（真 MySQL）加 2 例：

1. `reportsLedgerRowsWithoutCommodity`：写两笔账、不建商品行 → `orphanLedger` 里正好一条，
   `commodityCode` 对得上、`ledgerRows=2`、`lastId` 是第二笔的 id；`total` 把它算进去；
2. `noOrphanWhenCommodityExists`：商品行与账本都在 → `orphanLedger` 为空（防「NOT EXISTS 写反成 EXISTS」）。

再加 1 例单测守住聚合与截断：同一商品三笔账 → 一行（`ledgerRows=3`），不会被拆成三行。

变异（每条都要让至少一例红）：

- 把 `NOT EXISTS` 写成 `EXISTS` → 第 1、2 例同时红（方向反了）；
- 去掉 `GROUP BY` 与聚合 → 单测里「三笔账一行」红；
- `total` 仍按四类相加 → 第 1 例的合计断言红。

验收：stock 模块 108 → 111 条全绿；`./scripts/verify.sh --k8s-only` 退出 0；文档数字口径不变
（端点 7 个、curl 42 条——这件不加端点）。

## 9. 不做的事

- 不自动清账、不自动建商品行、不自动改余额；
- 不逐笔列出明细（只给商品维度的行数与最新 id）；
- 不加新指标、新告警、新端点；
- 不动「从未记账」「扣减无账」「账实不符」「账链断裂」四条的语义与上限；
- 不追溯「商品行是什么时候被删的」（没有删除审计，追不出来）。

## 10. 开发记录

落地：`StockReconcileRepository` 加 `findOrphanLedger(int limit)`，SQL 与第 3 节一字不差；
`findBalanceMismatches` 那句「记在设计文档第 9 节」改成指到本文件（第 9 节现在是「不做的事」，
原来那句引用早就指偏了）。`StockReconcileReport` 加 `List<OrphanLedger> orphanLedger` 与
`OrphanLedger(commodityCode, ledgerRows, lastId)`，`total` 的 javadoc 改成五类。`StockReconciler` 多跑
一条查询、逐项 `log.error`、合计与汇总日志都多一栏。端点与视图一行没动——它回的就是整份报告。

与设计的一处偏差：**第 8 节说要「再加 1 例单测守住聚合与截断」，实际写成了 IT**。聚合发生在 SQL 里
（`GROUP BY l.commodity_code` + `COUNT(*)`），用 mock 的 `StockReconcileRepository`「聚合」出来的结果
只是测试自己编的列表，测不出真 SQL 拆不拆行。所以三例全落在 `StockReconcilerIntegrationTest` 上：
「有账没货报一条并计入 total」（三笔账聚成一行、`lastId` 是最新那笔）、「商品行在就不报」、
以及被合进第一例的聚合断言。stock 模块 108 → 110 条全绿（不是设计里估的 111：少的就是那例单测）。

三条变异实测有效：

1. `NOT EXISTS` 写成 `EXISTS` → 方向反了，IT 里 6 条红（`healthyDatabaseReportsNothing` 也红了，
   因为它把正常商品的账全报成有账没货）；
2. `GROUP BY l.commodity_code` 改成 `GROUP BY l.id` → `expected: <1> but was: <3>`，聚合拆成了逐笔；
3. `total` 仍按四类相加 → `这一条也要算进合计，否则告警看不见它 ==> expected: <1> but was: <0>`。

坑一条：三种变异都只跑 `StockReconcilerIntegrationTest` 就够（单类 45 秒左右），全模块要六分钟往上；
但变异后**必须单跑一次确认还原**，否则第二次变异会叠在脏代码上（第一版忘了还原 `GROUP BY`，
第二个变异的数据直接跑在「逐笔」的 SQL 上，红的位置对不上）。

