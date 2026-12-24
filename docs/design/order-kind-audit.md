# 老库那批写歪的 kind 谁来说（`GET /order/kind-audit`）

## 1. 目标

上一件给 `order_tbl.kind` 加了 `CHECK`，**只对新库有效**：建表脚本里的约束对已有库不起作用（`CREATE TABLE IF NOT EXISTS` 见到表就跳过），老库要人手工跑一次 `ALTER`。于是有两种坏状态没有任何地方会说：

- **已经有脏行**：`kind` 里躺着 `stock`、`STOCKY`、`股票`。这些单在对账里只进 `unclassified` 的一个计数，在单笔体检里是 `UNKNOWN_KIND`——两处都「判不了」，而没人知道有几行、都是什么值；
- **约束加不上**：脏行存在时 `ALTER TABLE ... ADD CONSTRAINT` 直接报 3819，只说「被违反」，不说有几行、什么值。

要的是一个能回答「现在表里有多少行判不了、分别是什么值」的读口：启动时说一句，随时能查一次。

## 2. 现场

仓库里已经有同形的先例：`ReleaseSchemaCheck`（alert 服务）启动时查一次 `information_schema`，只说、不抛、给可直接粘贴的 `ALTER`。本件照这个形态做，但有两点必须不同：

- **它查的是 alert 库**（`release_record`），订单的库不归它看。想接进 `scripts/release.sh --status` 那条线，就得给订单服务加一个 URL 配置和一整套自检剧本——那是另一件事，不在本件里顺手做；
- **它查的是结构**（索引在不在），本件查的是**数据**（有几行值不合法）。结论不是「在/不在」而是「干净/几行脏/查不了」。

## 3. 口径

`GET /order/kind-audit` → `Result<OrderKindAuditView>`：

```json
{
  "clean": false,
  "dirty": [
    {"kind": "stock", "rows": 3},
    {"kind": "股票", "rows": 1}
  ],
  "nullRows": 12,
  "checkedAt": "2026-12-24T16:10:02+08:00"
}
```

- `dirty` 按 `rows` 倒序（先治人多的那类）；为空数组时 `clean=true`；
- `nullRows` 单独给，不算脏：`NULL` 是历史单的合法状态，但对账与体检都判不了它，值班需要知道「有多少单天生判不了」；
- `checkedAt` 是这次查询的时刻，不缓存。

查询：

```sql
SELECT kind, COUNT(*) AS rows FROM order_tbl
WHERE kind IS NOT NULL AND BINARY kind NOT IN ('STOCK', 'POINT')
GROUP BY kind ORDER BY rows DESC;
```

**`BINARY` 与约束用同一个比较口径**：不加的话 `'stock'` 会被 SQL 当成 `'STOCK'`，直接不计入脏行——而它恰恰是 Java 认不出来的那种值。两处口径不一致，这个体检就永远报「干净」。

启动时（`@Component` 构造里）查一次，三种结论：

| 结论 | 什么时候 | 打什么 |
| --- | --- | --- |
| `OK` | 没有脏行 | 一行 INFO，带上 `nullRows` |
| `DIRTY` | 有脏行 | 一行 WARN：总行数 + 每类值各几行 + 三条可粘贴的 SQL |
| `UNKNOWN` | 表不存在、库连不上、没权限 | 一行 WARN，带异常消息 |

**永不抛异常**：构造函数抛异常会让整个 Spring 上下文起不来。一个体检把服务挡在门外，比它想防的问题严重得多（与 `ReleaseSchemaCheck` 同一条理由）。

## 4. 为什么不塞进 `GET /order/reconciler`

那个报告回答的是「最近这一批单里，有没有扣不上的」——它带窗口（`limit`/`maxId`）、带游标回卷、带每类截断。本件回答的是「整张表有几行值不合法」，与窗口无关。混进去会让同一个响应里出现两种粒度，调用方分不清「0 条」是这批里没有还是全表没有（与之前拒绝把 `orderId` 塞进对账端点、拒绝把余额读口做成对账参数是同一条理由）。

## 5. 边界

- **只读**：不修数据、不自动回填 `NULL`、不自动改脏值；
- **只查 `kind`**：不查 `commodity_code`、`count` 的合法性（下单参数校验在 service 里做）；
- **不落表、不缓存**：每次查都是现算，`checkedAt` 说明时刻；
- **不加指标、不加告警**：脏行是「该跑一次 ALTER / 该修一次数据」的一次性状态，不是持续指标；把它做成 gauge 只会让看板上多一条永远不归零的线；
- **不做定时巡检**：启动一次 + 手动一次，够用；
- **不新增配置开关**：体检本身不写库、不调别的服务，没有关掉的理由。

## 6. 谁读谁写

- 写：没人写。订单的 `kind` 由 `OrderServiceImpl` 写，脏行来自人工修数据或别的生产者；
- 读：运维/值班（启动日志一次、`curl` 随时一次）、要跑 `ALTER` 的人（先看这个能不能加）。

## 7. 看得见吗

WARN 里给三条能直接粘的 SQL：

```sql
-- 看看是哪几行（最老的 50 条）
SELECT id, commodity_code, kind FROM order_tbl
WHERE kind IS NOT NULL AND BINARY kind NOT IN ('STOCK', 'POINT')
ORDER BY id LIMIT 50;
-- 改完之后再加约束（重复执行会报 1826，说明加过了）
ALTER TABLE order_tbl ADD CONSTRAINT ck_order_kind CHECK (BINARY kind IN ('STOCK', 'POINT'));
```

端点与启动日志说同一件事：`clean` / `dirty` / `rows` 两个字段名一样，值班对照日志与 `curl` 结果不用翻译。

## 8. 测试与验收

`OrderKindAuditTest`（真 MySQL，纯 JDBC，不启 Spring 上下文——体检组件只依赖 `JdbcTemplate`）：

1. 只有 `STOCK`/`POINT`/`NULL` → `clean=true`、`dirty` 为空、`nullRows` 等于插入的 `NULL` 行数；
2. 插 3 行 `stock` + 1 行 `股票` → `clean=false`，两类各 3/1 行，按行数倒序；
3. 表不存在 → `UNKNOWN`，**不抛异常**；
4. 查不动（连接已关/库不可用）→ `UNKNOWN`，不抛。

`OrderKindAuditControllerTest`（不启 Spring）：`Result` 形态、200、`data` 字段名。

反向变异两条：

- 把查询里的 `BINARY` 去掉 → 第 2 条必须红（`stock` 被当成 `STOCK`，体检报「干净」）；
- 表不存在时改成抛异常 → 第 3 条必须红。

验收：`./scripts/verify.sh -m athena-order-service` 通过（order 105 → 110）。

## 9. 不做的事

- 不在 `scripts/release.sh --status` 里加这条（要新增订单服务 URL 配置与一整套自检剧本，属另一件）；
- 不做定时巡检、不加指标与告警、不自动清理脏值、不回填 `NULL`；
- 不把体检结果写进 `/order/reconciler` 的报告里（第 4 节）；
- 不顺手检查其他表的其他列。
