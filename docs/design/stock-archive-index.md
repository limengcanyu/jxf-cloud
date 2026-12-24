# 归档扫的是全表

## 1. 目标

`stock_ledger` 的归档、`stock_deduct` 的归档，两条 SQL 都是 `DELETE ... WHERE created_at < ? LIMIT n`。这两张表和刚建的 `stock_adjust` 上，`created_at` 都只是**联合索引的第二个列**（`idx_commodity_created (commodity_code, created_at)`）或根本没有索引（`stock_ledger` 只有 `idx_commodity_id`）。

结果就是：**每一批 1000 行的删除，都要把整张表扫一遍**。表越大越慢，而归档偏偏是在表最大的时候跑的。

这一件只做一件事：给三张表的 `created_at` 补单列索引，并让 `/stock/schema` 能报出「这条索引在不在」——和第 40 件「超卖那条兜底还在不在」同一个理由，索引缺失同样是**服务照常启动、接口全部 200、只是越来越慢**的安静坏状态。

## 2. 现场

真库实测（MySQL 8.4.13，`stock_ledger` 20 万行，`created_at` 分布在最近 400 天，归档窗口 30 天）：

```sql
-- 没有 idx_created_at
EXPLAIN DELETE FROM stock_ledger WHERE created_at < NOW(3) - INTERVAL 30 DAY LIMIT 1000;
-- type: ALL, possible_keys: NULL, key: NULL, rows: 199144, Extra: Using where

-- 加 KEY idx_created_at (created_at) 之后
-- type: range, key: idx_created_at, key_len: 7, rows: 99694, Extra: Using where
```

`rows` 从 199144 掉到 99694 是优化器的估算；真正要命的是 `type`：`ALL` 意味着每一轮都从聚簇索引第一页开始扫，删满 `maxBatches`（默认 20）轮就是扫 20 遍全表。20 万行时这一轮还能忍，2000 万行时这一轮要跑十几分钟，而且是在主库上跑。

三张表的现状：

| 表 | 现有索引 | 归档 SQL 的 `WHERE` | 用得上吗 |
| --- | --- | --- | --- |
| `stock_ledger` | `uk_kind_ref (kind, ref_no)`、`idx_commodity_id (commodity_code, id)` | `created_at < ?` | 都用不上，全表扫 |
| `stock_deduct` | `uk_deduct_no (deduct_no)`、`idx_commodity_created (commodity_code, created_at)` | `created_at < ?` | 联合索引前导列不是它，全表扫 |
| `stock_adjust` | `uk_adjust_no`、`idx_commodity_created (commodity_code, created_at)` | 现在没有归档任务 | — |

## 3. 为什么联合索引顶不上

`(commodity_code, created_at)` 只能服务「先按商品、再按时间」的查询。`WHERE created_at < ?` 里没有 `commodity_code` 的等值条件，索引的第一列就用不上，优化器只能放弃它去扫全表。这是最左前缀原则，不是优化器保守。

反过来说，也不能把联合索引改成 `(created_at, commodity_code)`：`idx_commodity_created` 现在服务的是按商品查历史（对账、排查某件商品那一串账），调换顺序等于把这边的能力换到那边。

## 4. 为什么是索引，不是分区，也不是按 id 删

- **不改按 `id` 删**：`id` 自增，理论上「老的 id 一定老」，但 `created_at` 是写入时刻、`id` 是插入顺序，补数据、导入历史账都会让两者错位。按 `created_at` 删是**语义正确**的删法，错的是它没有索引。
- **不做分区**：`stock_ledger` 要按月分区就得把主键改成 `(id, created_at)`，这动的是表结构的根，牵扯 `uk_kind_ref`、对账的窗口函数、归档的 `NOT IN (SELECT MAX(id) ...)`。为一条归档 SQL 换分区，收益与风险不成比例。
- **不动归档的批次逻辑**：`batchSize`/`maxBatches` 是「单轮最多删多少」的保护，问题从来不在它，而在每批的定位成本。

## 5. 升级脚本必须幂等

`CREATE TABLE IF NOT EXISTS` 见到表就跳过，所以**已经建好的库不会因为重跑 `stock.sql` 而获得新索引**——这正是第 40 件那个坑。MySQL 8 又不支持 `ADD INDEX IF NOT EXISTS`（那是 MariaDB 的语法），重复执行会报 1061 `Duplicate key name`。

所以 `docs/sql/stock.sql` 里把索引写进建表语句（新库一次到位），另给一个升级脚本 `docs/sql/upgrade/2026-12-24-archive-index.sql`，用 `information_schema.STATISTICS` 判断再建：

```sql
-- 形如：有就跳过，没有才 ALTER；三个索引各一段
SET @exists := (SELECT COUNT(*) FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'stock_ledger'
                  AND INDEX_NAME = 'idx_created_at');
SET @sql := IF(@exists = 0,
               'ALTER TABLE stock_ledger ADD KEY idx_created_at (created_at)',
               'DO 0');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
```

`DO 0` 而不是 `SELECT 1`：后者会往脚本输出里吐一行结果，值班会以为出了事。

## 6. 体检要扩

`GET /stock/schema` 现在按名字报三条 `CHECK`。索引缺失和约束缺失是同一类问题（安静、只影响性能或兜底），所以不另开端点，直接把它扩成**三条约束 + 三条索引**：

| 表 | 名字 | 缺了补哪句 |
| --- | --- | --- |
| `stock_tbl` | `chk_stock_count` | `ALTER TABLE stock_tbl ADD CONSTRAINT chk_stock_count CHECK (count >= 0);` |
| `stock_ledger` | `chk_ledger_kind` | `ALTER TABLE stock_ledger ADD CONSTRAINT chk_ledger_kind CHECK (...);` |
| `stock_ledger` | `chk_ledger_delta` | `ALTER TABLE stock_ledger ADD CONSTRAINT chk_ledger_delta CHECK (...);` |
| `stock_ledger` | `idx_created_at` | `ALTER TABLE stock_ledger ADD KEY idx_created_at (created_at);` |
| `stock_deduct` | `idx_created_at` | `ALTER TABLE stock_deduct ADD KEY idx_created_at (created_at);` |
| `stock_adjust` | `idx_created_at` | `ALTER TABLE stock_adjust ADD KEY idx_created_at (created_at);` |

索引要查 `information_schema.STATISTICS`（`TABLE_CONSTRAINTS` 里没有索引），所以体检从一条查询变两条，结果合并成一个集合再逐条比对。表存在性检查从 2 张表（`stock_tbl`/`stock_ledger`）扩到 3 张（多一个 `stock_adjust`）——`stock_adjust` 不在的话，那句 `ALTER TABLE stock_adjust ...` 同样是误导。

响应结构不变（`allPresent` + `checked[{table,name,present,alter}]`），只是 `checked` 从 3 条变 6 条。**顺序固定**：先三条约束、后三条索引，值班照着从上往下贴。

## 7. 谁读谁写

- 写：升级脚本由人跑一次；`stock.sql` 管新库。
- 读：`GET /stock/schema`（现查、不缓存）、启动时查一次只 WARN。

## 8. 看得见吗

三处：`GET /stock/schema` 的 `checked` 里出现三条 `idx_created_at` 且 `present=true`；`SHOW INDEX FROM stock_ledger` 能看到；归档日志的耗时随表增长不再线性上升（这一条要靠人看，不进验收断言）。

## 9. 测试与验收

- `StockSchemaCheckTest`（真 MySQL）：
  1. 全在位 → `allPresent=true`、`checked` 6 条、全 `present`；
  2. 删掉一个索引（`ALTER TABLE stock_ledger DROP INDEX idx_created_at`）→ `allPresent=false`，只有那一条 `present=false` 且带 `ALTER`；
  3. `stock_adjust` 表不在 → 503 且提示先跑 `stock.sql`（原来只判两张表，这条要改）。
- 新增 `StockArchiveIndexTest`（真 MySQL，20 万行）：`EXPLAIN DELETE ... WHERE created_at < ? LIMIT 1000` 的 `type` 必须是 `range`、`key` 必须是 `idx_created_at`，三张表各一条。
- 反向变异：
  - A：`stock.sql` 里去掉 `stock_ledger` 的 `idx_created_at` → 第 2 条与 `StockArchiveIndexTest` 的 `stock_ledger` 用例必须红；
  - B：体检的索引查询读错表名（查 `TABLE_CONSTRAINTS` 而不是 `STATISTICS`）→ 第 1 条（6 条全 `present`）必须红。
- 验收：`mvn -o -pl :athena-stock-service test`，stock 136 → 140 上下；清容器。

## 10. 不做的事

- 不做分区、不改主键、不动 `uk_kind_ref`；
- 不把 `idx_commodity_created` 调换顺序；
- 不自动建索引（启动期 DDL 会锁表，多实例会撞车），体检只报不修；
- 不改归档的 `batchSize`/`maxBatches` 默认值——索引到位后这个上限才真正有意义，先不动；
- 不给 `stock_adjust` 加归档任务（那是另一件，见下一轮候选）；
- 不做「索引使用率」巡检，不读 `performance_schema`。

## 11. 开发记录

### 11.1 与设计的偏差

- **表存在性从 3 张查成 4 张**：设计只想着「三张表都要有这条索引」，写实现时才意识到 `stock_tbl` 也得在——它不在时整个库就是没初始化，先报 `stock_tbl` 比先报某条索引更像人话。`EXPECTED_TABLES` 因此是 4。
- **约束查询也带上了表名**（`CONCAT(TABLE_NAME, '.', CONSTRAINT_NAME)`）：约束名全局唯一，本来不必带；但索引名在三个表上重名，逐条比对要一个统一的键，两边都拼成 `表.名字` 之后 `check()` 里只有一个 `contains`，不用分两种查找。
- **`StockArchiveIndexTest` 用 20 万行 × 3 张表**，而不是挑一张表验：三张表的索引形状不同（账本原来只有 `(commodity_code, id)`、另外两张是 `(commodity_code, created_at)`），只验一张等于没验另外两张。

### 11.2 变异验证

| 变异 | 改法 | 红的用例 |
| --- | --- | --- |
| A | `stock.sql` 里去掉 `stock_ledger` 的 `KEY idx_created_at` | `StockArchiveIndexTest.ledgerArchiveUsesIndex`（`expected: <range> but was: <ALL>`，`rows=199469`） |
| B | 索引查询加一句 `AND TABLE_NAME = 'stock_ledger'`（只看一张表） | `reportsAllPresent`（第 74 行 `allPresent` 变 false）、`reportsMissingArchiveIndex`（「别的表的同名索引不能被连坐」） |

变异 B 先用「把 `STATISTICS` 写成 `TABLE_CONSTRAINTS`」试过一次，五条用例全红——但红在静态初始化抛 SQL 异常，不是红在断言上，这种红说明不了断言有没有用。换成「只查一张表」才有意义：索引存在、SQL 也合法，错的是**认的范围**。

### 11.3 验收

- `mvn -o -pl :athena-stock-service test`：**140 条全绿**（136 → 140：体检 +1、归档索引 +3）；
- 真库实测（MySQL 8.4.13，20 万行）：补索引前 `type=ALL, rows=199144`，补后 `type=range, key=idx_created_at`；
- 清容器：退出的 `org.testcontainers=true` 容器 + `docker volume prune -f`。

### 11.4 踩坑

- **`SET SESSION cte_max_recursion_depth` 灌不进递归 CTE**：`DriverManagerDataSource` 每条语句新开一个连接，`SET SESSION` 落在上一个连接里，紧接着的 `WITH RECURSIVE ... n < 200000` 仍被默认 1000 层掐死（报 3636）。灌数据那一段必须整段跑在同一个 `Connection` 上。
- **`catch (SQLException | IOException)` 写在只抛 SQL 的 try 上编译不过**：`Statement.execute` 不抛 `IOException`，Java 直接判「try 体里不能抛这个受检异常」。这个类里没有读文件的动作，把 `IOException` 去掉就行——是从隔壁 `StockSchemaCheckTest` 抄骨架时带过来的。
- **灌 20 万行把 Docker Desktop 的守护进程搞挂了**：探针容器 + 三张表各 20 万行之后，`docker info` 开始返回 500，`com.docker.backend.log` 里是 `Cannot connect to the Docker daemon at unix:///var/run/docker.sock`。重启 Docker Desktop 才恢复。教训是造数据要节制：这次每张表 20 万行、跑完容器没清就接着灌，峰值太高。
