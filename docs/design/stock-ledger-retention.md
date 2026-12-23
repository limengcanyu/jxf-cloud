# 库存账本的保留与归档

## 1. 目标

`stock_ledger` 每扣一次就长一行，没有上限。要能按窗口删旧账，**并且删完四条对账仍然零误报**。

这两件事在别处是分开的（`stock_deduct`、`order_request`、`point_conflict` 都是按 `created_at` 一删到底），
账本不行：它不是「忘了就忘了」的幂等记录，是**余额的推导依据**。删错一行，对账当场开始说谎。

## 2. 为什么不能照着幂等表那样删

幂等表里一行只代表「这个号我用过了」，删掉只是幂等窗口变短，业务读数不受影响。账本一行代表
「那一刻余额是多少」，对账直接读它：

- **账实对账**取每个商品的末笔 `balance_after` 当基准。某商品 200 天没动过，账全被删光，
  它就从「账实一致」掉进「从未记账」——余额明明挂着 100，报成「这商品没账」。
- **账链对账**看相邻两行。删掉中间一段，幸存的相邻行之间差的不再是一笔 delta。
  这条其实不严重：现有 SQL 用 `WHERE prev_balance IS NOT NULL`，第一个幸存行的 `prev` 是
  null，会被跳过，所以「截断点」本身不会被报成断链。

所以真正的约束只有一个：**每个商品的最后一行必须留下**。留下它，账实对账永远有基准；
账链从截断点之后重新开始算，也仍然是有意义的（它验的是「现在这段连续的账自洽不自洽」）。

## 3. 删除语句

```sql
DELETE FROM stock_ledger
 WHERE created_at < ?
   AND id NOT IN (SELECT keep_id FROM (
         SELECT MAX(id) AS keep_id
           FROM stock_ledger
          GROUP BY commodity_code
       ) t)
 LIMIT ?
```

三个细节：

- **`LIMIT` 分批。** 一次删到底会锁住大段行，长事务把从库延迟和 undo 一起顶上去。和幂等表归档同一套做法。
- **`NOT IN (SELECT ... GROUP BY ...)` 包一层派生表。** MySQL 不允许在 `DELETE` 的子查询里
  直接读同一张表，包成 `t` 才是合法写法（等价于「先算出来再删」，不是两次扫描的偷懒）。
- **判据是 `created_at`，不是 `id`。** `id` 是自增，但账本行可能因为补录而倒序插入；
  时间窗才是「保留多久」的语义。

## 4. 窗口与节奏

| 参数 | 默认 | 理由 |
| --- | --- | --- |
| `enabled` | `false` | 默认不动生产数据；要清的时候显式打开 |
| `retention` | `180d` | 账本是审计材料，比幂等表的 30 天要久；半年足够回答「这批货怎么没的」 |
| `batch-size` | `1000` | 与幂等表归档一致 |
| `interval` | `6h` | 一天四轮，够用；账本的增长速度是「每天扣减次数」，不是「每笔请求」 |

`retention` 小于 7 天、`batch-size` 小于 1、`interval` 小于 1 分钟都在构造期抛
`IllegalArgumentException`——参数写错要在启动时炸，不要等到凌晨删数据时才发现。

## 5. 观测

- 指标：`athena.stock.ledger.archive.deleted_total`（Counter，累计删除行数）、
  `athena.stock.ledger.archive.rows`（Gauge，当前行数）、`athena.stock.ledger.archive.failed_total`。
- 端点：`/actuator/stockLedgerArchive`，读快照（是否在跑、保留窗口、间隔、上轮删除数、当前行数）
  与手工触发一轮。
- 告警：`AthenaStockLedgerArchiveFailed`（`failed_total` 增长，`for: 30m`，warning）。

**不做「表增长」告警。** 幂等表有 `AthenaStockDeductTableGrowing`，是因为它正常应该稳定在窗口内；
账本按设计每个商品至少留一行，商品数量涨它就涨，拿行数报警只会变成噪音。

## 6. 测试与验收

核心那条：**删完旧账，对账四条仍然零误报**。构造方式是「多商品、每商品多笔、其中一部分推到窗口外」，
归档后跑一遍 `StockReconciler`，四个列表全空。

其余：

1. 每个商品的末笔一定留下（窗口外的商品也不例外）；
2. 窗口内的行一行不动；
3. 分批生效（批量 2、待删 5 行 → 一轮删 2 行，下一轮再删）；
4. 表不存在时不打死任务（记 failed，不抛）；
5. 端点：快照字段、手工触发、并发触发跳过、表缺失不抛；
6. 参数校验：窗口过短、批量非正、间隔过短。

变异验证：

- 去掉 `NOT IN (...)`（变成和幂等表一样一删到底）→ 「末笔留下」与「对账仍零误报」两条必须红；
- 去掉 `LIMIT` 或把判据换成 `id < ?` → 分批用例必须红。

## 7. 不做的事

- **不删末笔。** 没有「全清空」开关，哪怕窗口设成 0 天也至少留一行——否则对账失去基准，
  等于把账本删成一张废表。
- **不归档到冷表。** 与幂等表归档同一个理由：删了就删了，真要追溯就调大窗口。
- **不按商品粒度配置保留策略。** 现在没有「重要商品留十年」的需求，加了就是空配置。
- **不压缩、不重写账链。** 归档后的账链只保证「幸存段自洽」，不承诺「从开账起全程可验」。
  这是删旧账的必然代价，写在手册里，不靠代码掩盖。
- **不自动重算余额。** 与对账一致：不一致时不知道该信谁。

## 8. 已开发记录（2026-12-23）

### 8.1 落地内容

新增：`archive/StockLedgerArchiveProperties.java`、`StockLedgerArchiveMetrics.java`、`StockLedgerArchiver.java`、
`StockLedgerArchiveScheduler.java`、`StockLedgerArchiveConfiguration.java`、`StockLedgerArchiveEndpoint.java`；
`deploy/monitoring/prometheus/rules/athena-stock-ledger.yml`（`AthenaStockLedgerArchiveFailed`）。

改动：`application.yml` 加 `athena.stock.ledger-archive`（`enabled` / `retention` / `interval` 三个 env 可覆盖）；
`deploy/kubernetes/40-business-services.yaml` 给 stock 的 Deployment 加 `ATHENA_STOCK_LEDGER_ARCHIVE_ENABLED=true`
（与幂等归档同一个位置、同样的理由：不进共享 ConfigMap）；`docs/runbook.md` 补告警小节、端点表与读快照命令；
`README.md` / `TESTING.md` / `docs/design/README.md` 同步。

### 8.2 与幂等表归档的四处刻意不同

| | `stock_deduct` 归档 | `stock_ledger` 归档 |
| --- | --- | --- |
| 删除条件 | `created_at < ?` | `created_at < ?` **且** `id NOT IN (每商品 MAX(id))` |
| 窗口下限 | 1 天 | 7 天（审计材料，更短的窗口一定是配错） |
| 默认窗口 | 30 天 | 180 天 |
| 增长告警 | `AthenaStockDeductTableGrowing` | 没有——每商品至少一行，行数涨是设计内的 |

### 8.3 测试（`StockLedgerArchiveTest`，11 例，真 MySQL 8.4）

核心一条是 `archiveKeepsAllChecksClean`：构造「开账 400 天前 → 两笔扣减 300/200 天前」，
归档（窗口 180 天）后跑一遍 `StockReconciler`，四个列表必须全空。这一条同时钉住了三件事：

1. 开账行被删后，账链的幸存首行 `prev` 为 null，被 `WHERE prev_balance IS NOT NULL` 跳过，不误报断链；
2. 末笔（`balance_after=80`）留着，账实仍然一致；
3. `stock_deduct` 里的两条扣减记录也推到窗口外，否则它们会以「扣减无账」的形态冒出来
   —— 这是测试自身的构造细节，不是产品语义。

`keepsSoleRowOfQuietCommodity` 单独钉住「只有一行且 500 天前也照样留着」：没有这条，
删光的商品会被对账报成「从未记账」，而这正是设计第 2 节要防的那个误报。

### 8.4 变异验证

| 变异 | 结果 |
| --- | --- |
| 删掉 `NOT IN (SELECT MAX(id) … GROUP BY commodity_code)`（退回一删到底） | 5 条红：`keepsLastRowPerCommodity`、`keepsSoleRowOfQuietCommodity`、`deletesInBatches`、`recordsMetrics`、`archiveKeepsAllChecksClean` |
| `LIMIT %d` 写成 `LIMIT 1000000`（等于不分批） | `deletesInBatches` 单条红（期望删 4 实得 5） |

### 8.5 一个测试自身的坑

第一版把 `recordsMetrics` 的期望写成「删 2 行」——因为想当然地认为 `product-2` 那唯一一行也在窗口外。
实际它作为该商品的末笔被保留了，`deleted` 只有 1。这类「末笔恒留」导致的期望偏差在三个用例里同时出现
（`keepsLastRowPerCommodity` 也把「三行剩一行」写成了「剩两行」），都是照着旧归档的心算习惯写出来的。
**写期望值时先按「每个商品至少一行」过一遍账，别按时间窗直接算。**
