# 调整凭据没人收尾

## 1. 目标

`stock_adjust` 是第 42 件建的：盘点发现账实不符时，`operator` + `reason` + 四个数字一起落库，事后不用回放账链就能看懂那一笔。它现在只增不减——账本有归档、扣减幂等表有归档，这张表没有。

一张 `DATETIME(3)` + 三个 `VARCHAR` 的表，一年之后就是几十万到几百万行，而且是**没有一行是热数据**的表：查它永远是按单号点查或按时间翻旧账，最近一小时写进去的行也没人立刻看。

这一件给它补一个归档任务，形状与扣减幂等表那份一致（`DELETE ... WHERE created_at < ? LIMIT n` 分批、默认可关、有端点有指标）。

## 2. 现场

| 表 | 归档任务 | 窗口默认 | 删的条件 | 备注 |
| --- | --- | --- | --- | --- |
| `stock_ledger` | `StockLedgerArchiver` | 180 天 | `created_at < cutoff` | 额外保留每商品 `MAX(id)` 与对账点名行 |
| `stock_deduct` | `StockDeductArchiver` | 30 天 | `created_at < cutoff` | 删掉的键等于不再去重 |
| `stock_adjust` | **无** | — | — | 本件补 |

`created_at` 的索引在第 43 件已经补上（`idx_created_at`），所以这条 SQL 落地就是 `type=range`，不需要再动表结构。

写入侧只有 `POST /stock/adjust` 一个入口，而且只在盘点时才调——所以它不是「增长很快」，而是「永远不清」。这类表最容易被人忘掉：量不大，删不删都不影响当下，直到某天要做按时间范围的导出或对账。

## 3. 口径

- **按 `created_at` 删，不按 `id`**：`id` 是插入顺序，补录历史盘点时与 `created_at` 会错位；
- **窗口默认 365 天**：凭据是审计材料，比账本（180 天）留得更久；
- **默认关闭**（`athena.stock.adjust-archive.enabled=true` 才装配）：它会删数据，与另外两个归档同一个立场；
- **只删过期行，不搬冷表**：三个归档都是「删掉」而不是「归档到历史表」。冷表只是把增长换了个地方，查询还要多一跳；真要长期留存应该走库外备份，不是再加一张表；
- **单批 `batchSize=1000`、单轮最多 `maxBatches=20`、`interval=24h`**：这张表的日增量是「几次盘点」，一天一轮足够；上限存在只是防止窗口一次改小之后一轮删太大。

## 4. 比账本留得更久，以及删掉幂等键意味着什么

### 4.1 为什么 365 > 180

账本归档会把 180 天前的 `ADJUST` 行删掉（只留每个商品的最后一行）。**账本行没了之后，`stock_adjust` 是唯一还能说明「那天为什么少了 2 件」的东西**。如果凭据比账本先删，就会出现「账本被清、凭据也没了」的窗口，那时候账实差异只剩一个数字，没有原因。

窗口长短的约束方向因此是「凭据 ≥ 账本」，不是随便取个大数。

### 4.2 删掉 `adjust_no` 等于删掉幂等键

`stock_adjust.uk_adjust_no` 是幂等键：同一个盘点单号重发，服务端查不到凭据就会当成**新的一笔调整**。这在数值上是安全的——`targetCount` 的语义是「盘出来就是这个数」，重放一次还是置成同一个数，不像扣减那样会多扣。

但审计上会多出一笔：账本里多一行 `ADJUST`，`delta = target - 当时的库存`，`balance_after = target`。账链仍然连续（本笔快照 = 上笔快照 + 本笔 delta），所以对账的五条都不会报。

唯一会炸的情况是「凭据被删、账本那行还在」：`uk_kind_ref ('ADJUST', 'adjust-<号>')` 撞键 → `DuplicateKeyException` → 409。而 365 > 180 正好排除了这个组合——凭据还在时账本可能已删，凭据被删时账本一定已删。这条推理是 §4.1 那个方向的另一个理由。

## 5. 为什么再写一份，而不是抽一个通用归档器

三个归档的 SQL 都是「按时间删、分批、带上限」，看起来该抽。三种选择：

1. **抽成 `CreatedAtArchiver`，三处共用**：要传表名、指标、以及「账本那份的保护片段」和「行数采样」两个可选钩子。账本的保护片段是 `NOT IN (SELECT MAX(id) ... GROUP BY commodity_code)` 加一段动态 `NOT IN (?, ?, …)`，和另外两份根本不是一个形状；硬塞进去，读的人要先跳进钩子才知道这条 DELETE 到底删什么。
2. **调整归档复用 `StockDeductArchiver`**（它已经支持传表名）：但它的指标类型是 `StockDeductArchiveMetrics`，共用会让调整的删除量记到扣减的指标上，看板上分不开。
3. **再写一份 `StockAdjustArchiver`**：与扣减那份几乎逐行相同，80 行左右。

选 3。理由：形状已经分叉（账本那份与另外两份不同），合并的收益是少写 80 行，代价是把「为什么这一份多一个保护片段」藏进参数；而且要动两份已经跑绿的归档用例（12 + 14 条）。**如果将来有第四张表也要按时间归档，那时再抽**——三份里两份相同、一份不同，抽出来的边界才清楚。

## 6. 谁读谁写

- 写：调度每天一轮；`POST /actuator/stock-adjust-archive` 可手动跑一轮（需 `admin.enabled` + exposure）。
- 读：`GET /actuator/stock-adjust-archive` 给快照；`athena.stock.adjust.*` 指标进 Prometheus。
- 与 `/stock/adjust` 接口无关：归档不碰库存、不碰账本、不改任何一笔调整的结果。

## 7. 看得见吗

四处：

- `athena.stock.adjust.archive{result="deleted"}` 累计删除行数、`{result="failed"}` 失败轮数；
- `athena.stock.adjust.rows` 当前行数（每轮归档后采样一次，`COUNT(*)` 不进 Gauge supplier）；
- `athena.stock.adjust.archive.duration` 最近一轮耗时（秒）；
- 端点快照：`running` / `inFlight` / `retention` / `interval` / `deletedTotal` / `failedRounds` / `rows` / `lastDeleted` / `lastRunMillis` / `nextRunAt`。

不配套「表增长」告警：这张表的增量就是盘点次数，报出来没有可执行动作。

## 8. 边界

- 保留窗口下限 **90 天**：比这更短的窗口基本可以断定是配置写错（§4.1 的方向被破坏），构造时直接拒绝；
- 保留窗口**不校验与账本窗口的大小关系**：两个任务各配各的，服务端不在启动时读对方的配置去比对——多实例、动态配置下这种交叉校验很容易错怪；
- 归档失败**不重试**：下一轮按 `interval` 继续，失败计入 `failed`，与另外两个归档一致；
- 不并发跑：调度线程与端点触发用同一把锁，已有轮次在跑时另一侧拿 `skipped=true`。

## 9. 测试与验收

`StockAdjustArchiveTest`（真 MySQL，表用 `docs/sql/stock.sql` 建）：

1. 三条行（一条 400 天前、一条 200 天前、一条 1 小时前），窗口 365 天 → 只删 400 天那条，返回 `deleted=1`，另外两条还在；
2. 全部在窗口内 → `deleted=0`，行数不变；
3. 窗口外 2500 行、`batchSize=1000`、`maxBatches=2` → 单轮只删 2000 行（上限生效），再跑一轮删掉剩下 500；
4. `batchSize=1000`、窗口外 300 行 → 一轮删完 300 行并提前结束（不跑满 `maxBatches`）；
5. 指标：`deleted` 计数等于实际删除量、`rows` 采样等于表里剩余行数；
6. 保留窗口 30 天 → 构造 `StockAdjustArchiveScheduler` 抛 `IllegalArgumentException`（下限 90 天）。

反向变异两条：

- A：SQL 里的 `created_at < ?` 改成 `created_at > ?` → 第 1 条必红（删错方向，删掉的是最近那条）；
- B：去掉 `LIMIT`（一批删到底）→ 第 3 条必红（单轮删掉 2500 行，超过 `maxBatches × batchSize` 的上限）。

验收：`mvn -o -pl :athena-stock-service test`，stock 140 → 146 上下；清容器。

## 10. 不做的事

- 不搬冷表、不做导出、不做「归档前备份」；
- 不删账本、不删扣减记录、不改任何一笔调整的结果；
- 不做按商品/按单号的选择性删除；
- 不做「凭据 ↔ 账本」的对账检查（那是另一件，见 §4.2 的窗口约束）；
- 不给 `/stock/adjust` 加删除或撤销接口；
- 不在启动时交叉校验账本窗口。

## 11. 开发记录

### 偏差

| 设计 | 落地 | 原因 |
| --- | --- | --- |
| §9 列 6 条用例 | `StockAdjustArchiveTest` 12 条 | 照 `StockDeductArchiveTest` 的形状把端点、跳过、表缺失一并钉住，否则端点是零覆盖 |
| §9 第 4 条「提前结束」只说「不跑满 `maxBatches`」 | 用 `CountingJdbcTemplate` 数实际发出的 `DELETE` 条数（断言 1 条） | 只看删除行数分不清「跑了一轮删 300」和「跑两轮、第二轮删 0」——后者总行数也是 300 |
| §6 配置块 | `application.yml` 里三项都用环境变量（`ATHENA_STOCK_ADJUST_ARCHIVE_ENABLED/RETENTION/INTERVAL`），默认 `false` / `365d` / `24h` | 与 `ledger-archive` 保持同一写法，运维不用记两套 |

### 变异

| 变异 | 结果 |
| --- | --- |
| A：`WHERE created_at < ?` → `>` | 红 7 条，含第 1 条 `deletesOnlyRowsOlderThanCutoff`（窗口内被删）与第 2 条 `doesNothingWhenNothingIsOld` |
| B：去掉 `LIMIT` | 只红第 3 条 `deletesInBatchesRespectingUpperBound`：`expected: <2000> but was: <2500>`，单轮删穿上限口径被抓住 |

两条各自单红/单点红，说明用例不是互相兜底堆出来的。

### 验收

- `StockAdjustArchiveTest` 12 条全绿（首次即绿，无返工）；
- `mvn -o -pl :athena-stock-service test`：stock 140 → **152**，0 失败 0 错误；
- `python3 scripts/check_doc_numbers.py --root .` → `[docs] OK`；`spotless:check` 过。

### 踩坑

1. **`INSERT` 显式列名要含 `balance_after`**：第 42 件建表时漏过这列、补过一次；测试里手写 `INSERT` 时列名一多就容易照着旧记忆写，漏了就是 `Unknown column`。
2. **`COUNT(*)` 返回 `Long`**：`queryForObject(..., Long.class)` 拿到的是 `Long`，写 `assertEquals(2, metrics.rows())` 会因 `int`/`Long` 不匹配走错重载（`assertEquals(long, long)` 才能自动拆），断言值统一写 `2L`。
3. **同线程持锁再 `tryLock` 会成功**：`ReentrantLock` 可重入，验证「已有轮次在跑时跳过」必须另起线程持锁并 `CountDownLatch` 握手，否则测试永远走不到 `skipped` 分支。
4. **`DELETE` 计数要在 `update` 里数**：`JdbcTemplate` 的 `update` 是唯一出口，子类覆写 `update(String, Object...)` 才数得到；数 `execute` 会漏（内部也走 `update` 的重载）。
