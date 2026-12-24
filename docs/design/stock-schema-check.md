# 超卖那条兜底还在不在（`GET /stock/schema`）

## 1. 目标

库存库里最贵的一类错误是超卖，而它最后一道兜底是数据库上的 `CHECK`：

```sql
CONSTRAINT chk_stock_count CHECK (count >= 0)
```

这条约束是后来才加进 `docs/sql/stock.sql` 的（提交 `a869981`，与「扣减改条件更新」同一件）。**加之前建好的库不会因为重跑脚本而获得它**——`CREATE TABLE IF NOT EXISTS` 见到 `stock_tbl` 就跳过。于是有一种很安静的坏状态：代码里条件更新挡得住绝大部分超卖，但只要有一条路径绕过它（手工 SQL、将来别的写口），**负库存就能写进库且没人拦**。

要的是一个能回答「这几条兜底约束现在在不在」的读口：启动时说一句，随时能查一次，缺了给可直接粘贴的 `ALTER`。

## 2. 现场

`docs/sql/stock.sql` 里的四条约束，与它们各自防什么：

| 表 | 约束 | 防什么 | 什么时候有的 |
| --- | --- | --- | --- |
| `stock_tbl` | `chk_stock_count` | `count < 0` | `a869981`（后加） |
| `stock_ledger` | `chk_ledger_kind` | `kind` 不是 `IN`/`OUT`/`ADJUST` | `0e22d12`（建表就有） |
| `stock_ledger` | `chk_ledger_delta` | `OUT` 的 delta 不为负、非 `OUT` 的 delta 为 0 | `0e22d12`（建表就有） |

真正会缺的是第一条：它是在表已经存在之后才写进脚本的。后两条跟着建表走，除非有人拿别的 DDL 建过这张表，否则不会缺——但查的时候一起查，多一条查询不花钱。

**这与上一件（`order_tbl.kind`）不重复**：那件查的是「值里已经有不合法数据」，这件查的是「拦不合法数据的约束在不在」。一个管存量，一个管防线。

## 3. 口径

`GET /stock/schema` → `Result<StockSchemaView>`：

```json
{
  "allPresent": false,
  "checked": [
    {"table": "stock_tbl", "name": "chk_stock_count", "present": false,
     "alter": "ALTER TABLE stock_tbl ADD CONSTRAINT chk_stock_count CHECK (count >= 0);"},
    {"table": "stock_ledger", "name": "chk_ledger_kind", "present": true, "alter": null},
    {"table": "stock_ledger", "name": "chk_ledger_delta", "present": true, "alter": null}
  ],
  "checkedAt": "2026-12-24T16:40:11+08:00"
}
```

- `checked` 按上表的顺序固定输出三条，缺的和在的都列出来（值班一眼能看全，不用对照文档）；
- `alter` 只在缺失时有值，其余是 `null`；
- `allPresent` 是三条的与。

查询（一条 SQL 拿全，`IN` 里是常量）：

```sql
SELECT TABLE_NAME, CONSTRAINT_NAME FROM information_schema.TABLE_CONSTRAINTS
 WHERE TABLE_SCHEMA = DATABASE()
   AND CONSTRAINT_TYPE = 'CHECK'
   AND CONSTRAINT_NAME IN ('chk_stock_count', 'chk_ledger_kind', 'chk_ledger_delta');
```

按**名字**认，不按列认：`CHECK` 的表达式在 `information_schema.CHECK_CONSTRAINTS` 里是一段文本，解析它去核对「是不是 `count >= 0`」既脆又没必要——名字对得上就说明是这条脚本加的那条。

启动时（`@Component` 构造里）查一次：

| 结论 | 打什么 |
| --- | --- |
| 三条都在 | 一行 INFO |
| 缺几条 | 一行 WARN：缺哪几条 + 每条对应的 `ALTER` |
| 查不动 | 一行 WARN，带异常消息 |

**永不抛**：构造函数抛异常会把库存服务挡在门外，而它要防的是「少一条约束」（`ReleaseSchemaCheck` 同一条理由）。

## 4. 为什么不复用 alert 服务的 `/release/schema`

那条链查的是 `release_record` 的索引，跑在 alert 服务的库上。库存库是另一个实例/另一个 schema，alert 服务连不到，也不该连——让一个服务的启动体检去连别人的库，是把部署拓扑写进代码。库存自己的约束由库存自己报。

## 5. 边界

- **只读**：不建约束、不跑 `ALTER`（启动期 DDL 锁表，多实例还会撞车；`ReleaseSchemaCheck` 已经定了这个立场）；
- **只查这三条**：不扫全库的约束，不做「期望结构 vs 实际结构」的全量 diff；
- **不校验表达式**，只认名字（第 3 节）；
- **不落表、不缓存**：`checkedAt` 说明时刻；
- **不加指标、不加告警**：缺约束是「一次 `ALTER` 就完事」的部署状态，不是持续指标；
- **不做定时巡检**：启动一次 + 手动一次。

## 6. 谁读谁写

- 写：没人写。约束由运维执行 `ALTER` 加上；
- 读：值班（启动日志）、要给老库补约束的人（先看这个知道缺几条）、发布后自查的人。

## 7. 看得见吗

WARN 一行带全部缺失项与 `ALTER`，可以直接复制执行：

```sql
ALTER TABLE stock_tbl ADD CONSTRAINT chk_stock_count CHECK (count >= 0);
```

端点与日志说同一件事：`present` 与日志里的「缺 / 在」一一对应，字段名不用翻译。

## 8. 测试与验收

`StockSchemaCheckTest`（真 MySQL，纯 JDBC，表用 `docs/sql/stock.sql` 建——先验「全在」）：

1. 刚建好的库：三条都在，`allPresent=true`，`alter` 全为 `null`；
2. `ALTER TABLE stock_tbl DROP CHECK chk_stock_count` 之后：`allPresent=false`，缺的那条带 `alter`，另外两条仍 `present=true`；
3. 表不存在（连到 `information_schema`）：构造不抛，现查抛 503；
4. 库连不上：同上。

`StockSchemaCheckControllerTest`（不启 Spring）：`Result` 形态与 `data` 原样。

反向变异两条：

- 把「三条都在才算全在」改成「查到的都算」→ 第 2 条必须红；
- 构造函数不再兜异常 → 第 3、4 条必须红。

验收：`./scripts/verify.sh -m athena-stock-service` 通过（stock 113 → 117）。

## 9. 不做的事

- 不自动建约束、不自动跑 `ALTER`、不做定时巡检；
- 不做全量结构 diff、不解析 CHECK 表达式、不查索引（索引那条在 alert 服务已有先例，这里只做约束）；
- 不加指标与告警、不落表、不加配置开关；
- 不顺手改 `stock.sql` 里那三条 DDL（它们本身没问题：`chk_ledger_kind` 大小写不敏感这件事对 SQL 查询无影响——账本查询全走 `WHERE kind = 'OUT'`，同样大小写不敏感，不会认错）。