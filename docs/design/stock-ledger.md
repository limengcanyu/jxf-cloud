# 库存账本与对账（stock-service）

## 1. 目标

积分侧早就有一份「余额 + 流水 + 对账」，库存侧只有一半：

- `stock_tbl.count` —— 当前库存，扣减走一条带条件的 UPDATE；
- `stock_deduct` —— 幂等记录，`deduct_no` 唯一，插进去才算「这次扣减是我的」。

`stock_deduct` 看起来像流水，其实不是账：它没有期初、没有入库、没有调整，也没有扣完之后的余额快照。于是三个问题现在都答不上来：

1. **「这 100 件是怎么没的」** —— 只能翻 `stock_deduct`，但不知道从多少开始数的。
2. **「余额和明细对不对得上」** —— 没有可比的两份数：一份是余额，另一份只有一个「我扣过」的标记。
3. **「有没有扣减记了、余额没动」** —— 扣减和记幂等键在同一事务里，正常不会分叉，但手工改库、事务边界写错、将来有人绕过 `StockService` 直接 UPDATE 都会，而分叉之后没有任何地方会发现。

这一件做两件事：给库存加一本**账本**（每次变动一行，带变动后余额），再加一个**只读对账**（账实相符、账链连续、扣减有账）。

## 2. 为什么账本要记 `balance_after`

最省的账本只记「变了多少」，期望余额靠累加算出来。不这么做，因为累加只能验「总账」，验不了「过程」：

- 有人手工 `UPDATE stock_tbl SET count = count - 5`，账本没有这一笔——累加法同样算不平，但只能告诉你「差 5」，说不出差在哪一笔、什么时候差的。
- 记 `balance_after` 之后，第 i 笔的 `balance_after` 必须等于第 i-1 笔的 `balance_after + delta`，账链一断就定位到具体那一行。
- 最后一笔的 `balance_after` 与 `stock_tbl.count` 直接比对，就是「账实相符」，不需要期初也能判。

代价是每笔多存一个 int，换来「断在哪一行」的能力，值。

## 3. 表

```sql
CREATE TABLE IF NOT EXISTS stock_ledger
(
    id             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    commodity_code VARCHAR(255)    NOT NULL COMMENT '商品编码',
    kind           VARCHAR(16)     NOT NULL COMMENT 'IN 入库 / OUT 出库 / ADJUST 调整',
    delta          INT             NOT NULL COMMENT '带符号变动，OUT 为负',
    balance_after  INT             NOT NULL COMMENT '本笔之后的库存快照',
    ref_no         VARCHAR(64)     NOT NULL COMMENT '来源单号：OUT 用 deduct_no，期初用 opening-<商品>',
    created_at     DATETIME(3)     NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_kind_ref (kind, ref_no),
    KEY idx_commodity_id (commodity_code, id),
    CONSTRAINT chk_ledger_kind CHECK (kind IN ('IN', 'OUT', 'ADJUST')),
    CONSTRAINT chk_ledger_delta CHECK ((kind = 'OUT' AND delta < 0) OR (kind <> 'OUT' AND delta <> 0))
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='库存账本';
```

三个约束都在数据库里兜：

- `uk_kind_ref` 让同一笔扣减（同一个 `deduct_no`）不可能记两次账——重放、重试、补记都撞这个键。
- `chk_ledger_kind` 把类型收成闭集，防止将来有人写 `'out'` 或 `'DEDUCT'` 导致对账查不到。
- `chk_ledger_delta` 钉住方向：出库必须是负数，其它类型不能是 0（0 变动没有记账意义）。

## 4. 记账点

只改一处：`StockServiceImpl.deduct`，在 `stockMapper.deduct(code, count)` 成功之后、方法返回之前，同一事务里插一行：

```java
stockLedgerMapper.insert(new StockLedger()
        .setCommodityCode(code)
        .setKind(StockLedger.OUT)
        .setDelta(-count)
        .setBalanceAfter(remaining(code))
        .setRefNo(deductNo)
        .setCreatedAt(LocalDateTime.now(ZONE)));
```

三个「必须」：

1. **必须同事务。** 扣减成功但记账失败，账本立刻与余额分叉；记账进不去就让整个扣减回滚，宁可让调用方重试。
2. **必须在 UPDATE 之后读余额。** `stockMapper.deduct` 是 `UPDATE ... WHERE count >= ?`，它会持有该行的行锁直到事务结束；紧接着 `SELECT count` 读到的就是本事务写后的值，且别的事务进不来。反过来（先读余额再 UPDATE）就会有两个事务读到同一个旧值，账链交错。
3. **必须用 `deduct_no` 当 `ref_no`。** 幂等键已经是「这一笔」的唯一标识，账本复用它，对账时 `stock_deduct` 与 `stock_ledger` 能直接 join。

幂等命中（撞 `uk_deduct_no`）的路径**不记账**：那一笔的账在第一次成功时就写过了，重放再写一次会被 `uk_kind_ref` 挡住。

`product-2` 的 Seata 演示分支（抛 `RuntimeException`）在 claim 之前，不受影响。

### 4.1 期初怎么补

账本从零开始，而 `stock_tbl` 里已经有 100。给每个还没有账的商品补一条 `IN` 期初，`balance_after` 取当下余额：

```sql
INSERT INTO stock_ledger (commodity_code, kind, delta, balance_after, ref_no, created_at)
SELECT s.commodity_code, 'IN', s.count, s.count, CONCAT('opening-', s.commodity_code), NOW(3)
FROM stock_tbl s
WHERE s.count > 0
  AND NOT EXISTS (SELECT 1 FROM stock_ledger l WHERE l.commodity_code = s.commodity_code);
```

`NOT EXISTS` 让它幂等：重复执行不会给同一个商品开第二次账；`ref_no` 带 `opening-` 前缀，和真实入库单区分开。

这条语句的含义要写清楚——**它不追溯历史**。开账之前发生过的扣减没有账，账本从开账这一刻开始记；对账的「扣减无账」检查也以每个商品的开账时间为下界（见 5.3），不会把开账前的扣减报成漏账。

## 5. 对账八条检查

对齐积分对账的做法：一条 SQL 拿全，只报告不修复。

### 5.1 账实不符

```sql
SELECT s.commodity_code AS commodity_code,
       s.count AS balance,
       l.balance_after AS ledger_balance,
       s.count - l.balance_after AS diff
FROM stock_tbl s
JOIN (SELECT commodity_code, balance_after
      FROM (SELECT commodity_code, balance_after,
                   ROW_NUMBER() OVER (PARTITION BY commodity_code ORDER BY id DESC) AS rn
            FROM stock_ledger) t
      WHERE t.rn = 1) l
  ON l.commodity_code = s.commodity_code
WHERE s.count <> l.balance_after
LIMIT ?
```

取每个商品 id 最大的那一行（`ROW_NUMBER()` 倒序取 1），就是最新余额。`diff` 正数是「账上说没这么多」，负数是「账上比实际多」。

### 5.2 账链断裂

```sql
SELECT commodity_code, id, delta, balance_after, prev_balance,
       balance_after - (prev_balance + delta) AS diff
FROM (SELECT commodity_code, id, delta, balance_after,
             LAG(balance_after) OVER (PARTITION BY commodity_code ORDER BY id) AS prev_balance
      FROM stock_ledger) t
WHERE prev_balance IS NOT NULL
  AND balance_after <> prev_balance + delta
LIMIT ?
```

每个商品的第一笔（`prev_balance IS NULL`）跳过——它的前一笔是期初之前的世界，无从校验。

这条能抓到手改账本、乱序补记、并发写坏 `balance_after` 三类问题，而且直接给出 `id`，点进去就是那一行。

### 5.3 扣减有记录但没账

```sql
SELECT d.deduct_no AS deduct_no, d.commodity_code AS commodity_code, d.count AS count
FROM stock_deduct d
JOIN (SELECT commodity_code, MIN(created_at) AS opened_at
      FROM stock_ledger
      WHERE kind = 'IN'
      GROUP BY commodity_code) o
  ON o.commodity_code = d.commodity_code
LEFT JOIN stock_ledger l
  ON l.commodity_code = d.commodity_code AND l.kind = 'OUT' AND l.ref_no = d.deduct_no
WHERE d.created_at >= o.opened_at
  AND l.id IS NULL
LIMIT ?
```

`d.created_at >= o.opened_at` 是开账下界，专门避免把开账前的历史扣减报成漏账。没有账的商品（`JOIN` 不上 `o`）不在这一条里报，它们由 5.4 负责。

### 5.4 有库存但从未记账

```sql
SELECT s.commodity_code AS commodity_code, s.count AS balance
FROM stock_tbl s
LEFT JOIN stock_ledger l ON l.commodity_code = s.commodity_code
WHERE l.id IS NULL
LIMIT ?
```

新商品加了库存却没走开账语句、或者有人建了商品忘了记账。和 5.1 分开报，因为处置不一样：5.1 是「账错了」，这一条是「根本没账」。

### 5.5 有账没货

```sql
SELECT l.commodity_code AS commodity_code, COUNT(*) AS ledger_rows, MAX(l.id) AS last_id
FROM stock_ledger l
WHERE NOT EXISTS (SELECT 1 FROM stock_tbl s WHERE s.commodity_code = l.commodity_code)
GROUP BY l.commodity_code
LIMIT ?
```

上面四条都看不到这种行：5.1 从 `stock_tbl` 出发（`JOIN` 不上），5.2 只看账本内部（它自己连续），5.3 从 `stock_deduct` 出发，5.4 也从 `stock_tbl` 出发。账本里记着、商品行没了，正是这一条要抓的（详见 [有账没货](stock-orphan-ledger.md)）。

按商品聚合成一行：一件被删的商品可能留着几万笔账，逐笔列只会把同一个商品重复报满上限；给行数与最新 `id` 就够定位。

### 5.6 调整凭据有、账本没有

```sql
SELECT a.adjust_no AS adjust_no, a.commodity_code AS commodity_code,
       a.delta AS delta, a.created_at AS created_at
FROM stock_adjust a
JOIN (SELECT MIN(created_at) AS ledger_from FROM stock_ledger) w
WHERE a.created_at >= w.ledger_from
  AND NOT EXISTS (SELECT 1 FROM stock_ledger l
                  WHERE l.kind = 'ADJUST'
                    AND l.ref_no = CONCAT('adjust-', a.adjust_no))
LIMIT ?
```

调整和扣减的写法不一样，是因为两张表的归档窗口**故意不同**：账本留 180 天、调整凭据留 365 天。180~365 天之间的凭据，它的账本行已经被归档删掉，报出来就是误报。

所以下界不能硬编码「180 天」，也不能去读归档配置——配置改了、对账口径跟着漂，两个数字迟早对不上。这里取**账本自身最早一行的 `created_at`**：账本覆盖到哪儿，就只对账到哪儿，归档怎么裁剪都自动自适应（详见 [调整凭据 ↔ 账本对账](stock-adjust-ledger-recon.md)）。

一个刻意的边界：账本为空时 `MIN(created_at)` 是 `NULL`，`a.created_at >= NULL` 求值为 `NULL`，**一条都不报**。看起来像漏报，其实是正确地不报——账本被清过的场景该由别的检查去说，而「所有凭据都没账」这种结论会把真正的异常埋掉。实现里不要补 `OR w.ledger_from IS NULL`。

### 5.7 账本有调整、凭据没有

```sql
SELECT l.ref_no AS ref_no, l.commodity_code AS commodity_code,
       l.delta AS delta, l.created_at AS created_at
FROM stock_ledger l
WHERE l.kind = 'ADJUST'
  AND NOT EXISTS (SELECT 1 FROM stock_adjust a
                  WHERE CONCAT('adjust-', a.adjust_no) = l.ref_no)
LIMIT ?
```

这一条**不设下界**：凭据窗口比账本长，账本行还在的时候凭据必然还在，报出来就是真丢了。`ref_no` 不带 `adjust-` 前缀的 `ADJUST` 行也一起报——那说明有人在调整链路之外往账本里塞了 `ADJUST` 行，来路本身就要查。

### 5.8 调整凭据与账本配对字段不符

```sql
SELECT a.adjust_no AS adjust_no,
       a.commodity_code AS adjust_commodity, l.commodity_code AS ledger_commodity,
       a.delta AS adjust_delta, l.delta AS ledger_delta,
       a.balance_after AS adjust_balance, l.balance_after AS ledger_balance
FROM stock_adjust a
JOIN stock_ledger l
  ON l.kind = 'ADJUST'
 AND l.ref_no = CONCAT('adjust-', a.adjust_no)
WHERE a.commodity_code <> l.commodity_code
   OR a.delta <> l.delta
   OR a.balance_after <> l.balance_after
LIMIT ?
```

前面两条管「有没有」，这一条管「对不对」：同一笔调整两边都在，但商品、变动量、调整后余额有一项对不上，仍然是账不平。

只比这三项。`balance_before` 账本没有这一列，比不了；`created_at` 在两边是两次 `now()` 调用，差一档毫秒是噪音不是缺陷。

## 6. 端点与指标

`GET /stock/reconciler`（只读，走 `Result`）：

```json
{
  "code": 0,
  "message": "ok",
  "data": {
    "checkedAt": "2026-12-23T15:04:05.123+08:00",
    "maxMismatch": 20,
    "balanceMismatches": [{"commodityCode": "product-1", "balance": 97, "ledgerBalance": 100, "diff": -3}],
    "brokenLinks": [],
    "deductsWithoutLedger": [{"deductNo": "d-1", "commodityCode": "product-1", "count": 2}],
    "missingLedger": [],
    "orphanLedger": [{"commodityCode": "product-9", "ledgerRows": 3, "lastId": 81234}],
    "adjustsWithoutLedger": [{"adjustNo": "A-1", "commodityCode": "product-1", "delta": 20, "createdAt": "2026-12-24T10:00:00"}],
    "orphanAdjustLedger": [{"refNo": "adjust-A-2", "commodityCode": "product-1", "delta": 7, "createdAt": "2026-12-24T10:05:00"}],
    "adjustMismatches": [{"adjustNo": "A-3", "adjustCommodity": "product-1", "ledgerCommodity": "product-2", "adjustDelta": 20, "ledgerDelta": 25, "adjustBalance": 120, "ledgerBalance": 125}],
    "total": 3
  }
}
```

八条明细都给（不是只给条数），因为运维拿到 `commodityCode` 或 `id` 才能往下查；`max-mismatch` 截断，超出的下一轮还能查出来。

| 指标 | 类型 | 说明 |
| --- | --- | --- |
| `athena.stock.reconcile.mismatch` | Counter | 累计发现的不一致条数 |
| `athena.stock.reconcile.last.mismatch` | Gauge | 最近一轮不一致条数，告警看它 |

都不带 `commodityCode` 标签：商品编码基数不可控，打标签会把 Prometheus 打爆，具体商品只进日志与端点返回。

告警规则 `deploy/monitoring/prometheus/rules/athena-stock-reconcile.yml`：

- `AthenaStockReconcileMismatch`：`athena_stock_reconcile_last_mismatch > 0`，持续 10 分钟，`critical`。理由同积分：账不平没有「轻微」这一档。

## 7. 调度

和积分对账、归档任务同一套写法：`SmartLifecycle` + 单线程 `ScheduledExecutorService`，不依赖 `@EnableScheduling`，单轮异常只记日志。

| 配置 | 默认 | 说明 |
| --- | --- | --- |
| `athena.stock.reconcile.enabled` | `false` | 默认关闭：对账是全表扫描，不该在每个开发环境里跑 |
| `athena.stock.reconcile.interval` | `24h` | 扫描间隔 |
| `athena.stock.reconcile.max-mismatch` | `20` | 单条查询最多返回多少条，防止一次日志刷屏 |

端点不依赖 `enabled`：关着调度也能手工跑一次，这是运维排查时最常用的路径。

## 8. 测试与验收

| 测试类 | 覆盖点 |
| --- | --- |
| `StockLedgerIntegrationTest`（真库） | 扣减成功写一行 `OUT`、`delta=-count`、`balance_after` 等于扣完后余额；幂等重放不写第二行；库存不足回滚时账本也没有行；`product-2` 抛异常时账本无行；并发 20 个扣减后账链连续且末笔等于余额 |
| `StockReconcilerIntegrationTest`（真库） | 正常库零误报；改大/改小余额各查出 1 条且 `diff` 符号正确；手改中间一笔 `balance_after` 被账链检查抓到；删掉一笔 `OUT` 被「扣减无账」抓到；新建商品不记账被「从未记账」抓到；开账前的历史扣减不误报；`max-mismatch` 截断生效 |
| `StockReconcilerTest`（单测） | 上下文装配：`enabled=false` 时没有 scheduler、端点仍在；`enabled=true` 时有 scheduler 且关闭会停线程；配置非法值（`interval<=0`、`maxMismatch<=0`）启动即报错 |
| `StockLedgerIntegrationTest`（真库，schema 部分） | 逐条断言三个 CHECK 与一个唯一键真的在库里生效（插非法 `kind`、正数 `OUT`、重复 `(kind,ref_no)` 都必须失败） |

验收标准：

1. 正常库跑对账零误报——对账自己制造噪音等于没有。
2. 五类问题都能定位到 `commodityCode` / `deduct_no` / `id`，并给出差额（「有账没货」给的是行数与最新 `id`）。
3. 扣减路径多一次 insert，压测下不改变「不超卖」的结论（`chk_stock_count` 仍然是最后一道）。
4. 全仓回归通过，`verify.sh --k8s-only` 全 OK。

## 9. 不做的事

- **不自动修复**。与积分对账同一条理由：不一致时无法判断该信谁，自动重算会把人工调整抹掉，而且没有审计留痕。
- **不回填历史账**。开账之前发生过的扣减补不出来（`stock_deduct` 没有余额快照），硬补只能靠猜，比空着更危险。
- **不做预占 / 冻结库存**。那是「可用量 = 现存量 - 预占量」的另一套模型，要改扣减语义与超卖判定，属于独立话题。
- **不做多仓 / 批次维度**。现在一个商品一个余额，加仓库和批次要改主键与全链路，先要账实相符。
- **不按时间段抽样对账**。全表扫描一天一次可以接受，先要正确性。
- **不加分布式锁**。只读查询多实例并发跑结果一致，只是日志重复。
## 10. 已开发记录（2026-12-23）

### 10.1 落地内容

新增：

- `docs/sql/stock.sql` 追加 `stock_ledger`（三条 CHECK + `uk_kind_ref` + `idx_commodity_id`）与末尾的开账语句；
- `entity/StockLedger.java`、`mapper/StockLedgerMapper.java`；
- `reconcile/StockReconcileProperties.java`、`StockReconcileRepository.java`、`StockReconciler.java`、
  `StockReconcileScheduler.java`、`StockReconcileConfiguration.java`、`StockReconcilerController.java`、
  `StockReconcileReport.java`（四个明细 record 都是嵌套类型）；
- `deploy/monitoring/prometheus/rules/athena-stock-reconcile.yml`（`AthenaStockReconcileMismatch`）。

改动：

- `StockServiceImpl.deduct`：扣减成功后读回余额、同事务记一行 `OUT`；
- `application.yml`：`athena.stock.reconcile.{enabled,interval,max-mismatch}`；
- `StockDeductIntegrationTest.clean()` 与 `StockServiceImplTest`（补 `@Mock StockLedgerMapper` + 两条用例）；
- `docs/runbook.md` 补 `AthenaStockReconcileMismatch` 小节，`README.md` / `TESTING.md` / `docs/design/README.md` 同步。

### 10.2 装配与积分对账的一处刻意不同

积分对账整体挂在 `@ConditionalOnProperty` 上（没端点，跟着开关走）。这里拆成两层：

- 对账器 `StockReconciler` 始终装配 —— `GET /stock/reconciler` 是排查时最常用的入口，
  不能因为「定时器关着」就用不了；
- 只有 `StockReconcileScheduler` 受 `enabled` 控制。

`StockReconcilerTest.reconcilerOnlyByDefault` 钉住了这个差别（默认 1 个 reconciler、0 个 scheduler）。

### 10.3 变异验证

| 变异 | 结果 |
| --- | --- |
| 注释掉 `recordLedger(...)` 调用（只扣不记） | 账本 3 条用例红：`writesOutLedgerRow`、`replayDoesNotWriteSecondRow`、`concurrentDeductsKeepChainContinuous` |
| 账实 SQL 的 `WHERE s.count <> l.balance_after` 改成 `WHERE 1 = 1` | 对账 4 条红：正常库不再零误报、`recordsMetrics` 的 Gauge 也错、`findsBrokenLink` 与 `findsMissingLedger` 的「不该进这一栏」被打破 |

### 10.4 三个坑

1. **改一笔快照会断两处。** 第一版断言「改中间一笔 → 断链 1 条」，实测 2 条：它自己
   （`balance_after` ≠ 上一笔 + 本笔 delta）和它的下一笔（下一笔的 `prev` 变成了被改后的值）。
   这不是 bug，是逐行判断的必然结果；断言改成逐条校验两行各自的 `diff`（-2 与 +2）。
2. **并发屏障的方数必须等于线程数。** 第一版线程池 `newFixedThreadPool(min(n, 8))` + `CyclicBarrier(n)`，
   20 笔任务时线程只凑到 8 方，全部 `BrokenBarrierException`。
3. **`StockServiceImplTest` 加了依赖必须补 `@Mock`。** `@InjectMocks` 不会给新增的
   `StockLedgerMapper` 造代理，不补就是成功路径 NPE——而失败路径（参数校验、库存不足前）不碰记账，
   所以只有「成功」那几条会红，很容易误判成偶发。
