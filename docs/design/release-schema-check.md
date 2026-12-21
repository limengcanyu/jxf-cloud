# 脚本改了、没人跑 ALTER：启动时看一眼关键索引在不在

相关代码：`ReleaseSchemaCheck`、`docs/sql/alert.sql`、`ReleaseSchemaCheckTest`、
`ReleaseReportIntegrationTest`。

## 1. 问题

上一件给 `release_record` 加了 `KEY idx_release_image (image_tag, kind)`，但那条索引**只写进了建表脚本**：

```sql
CREATE TABLE IF NOT EXISTS release_record ( ... )
```

已有库执行这个脚本什么都不会发生——表已存在，`IF NOT EXISTS` 直接跳过。现网要人手工跑一次

```sql
ALTER TABLE release_record ADD KEY idx_release_image (image_tag, kind);
```

于是有一种很安静的坏状态：**代码上线了、索引没加**。服务照常启动、`/release/*` 全部返回 200，
只是「横跳史」与 `?image=` 退回全表扫。这件事没有任何地方会响——发布记录攒到万级之前，
它也不慢到能被发现。

## 2. 设计：启动时查一次，只说，不做

新增 `ReleaseSchemaCheck`（`@Component`），构造时问一次 `information_schema`：

```sql
SELECT COLUMN_NAME FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'release_record'
   AND INDEX_NAME = 'idx_release_image'
 ORDER BY SEQ_IN_INDEX
```

三种结论：

| 结论 | 什么时候 | 打什么 |
| --- | --- | --- |
| `OK` | 索引在、列顺序是 `image_tag, kind` | 一行 INFO |
| `MISSING` | 索引不存在，或列顺序反了 | 一行 WARN，**带可以直接粘的 ALTER 语句** |
| `UNKNOWN` | 表不存在、库连不上、没权限 | 一行 WARN：「没查成，不影响启动」 |

**为什么顺序也要对**：`(kind, image_tag)` 这条索引对横跳史有用、对 `?image=` 完全没用
（最左前缀），正是上一件钉住顺序的理由。存在但顺序不对，等于半条索引——必须和「没有」一样报出来。

**为什么只查这一条**：`idx_release_app_finished`、`idx_release_finished` 是建表就有、
除非整张表重建否则不会缺；漏的只可能是**后加的**那条。多查几条不会更安全，只会让这段代码
和 DDL 的每一次改动绑在一起。

**为什么不自动建索引**：DDL 在启动期跑有三个具体的问题——大表加索引会锁表、几个实例同时启动
会撞在一起、失败之后服务是「起来了但没索引」还是「没起来」说不清。索引是运维动作，
服务的责任是把「现在没有」说清楚，而不是替人决定什么时候动表。这条和 [值班先看状态](release-status-command.md)
里「读不到就写算不出、不猜」是同一个立场。

**为什么永不抛异常**：构造函数抛异常会让整个 Spring 上下文起不来。一个「结构体检」把服务
挡在门外，比它想防的问题严重得多；何况 `UNKNOWN` 的三种成因里，有两种（库不可用、没权限）
本来就不该由这个组件来定性。

状态留在字段里（`state()` / `columns()` / `alterStatement()`），不新开端点：
`/release/*` 的接口数被 `ReleaseReportControllerEnvironmentTest` 钉在 11，为一个「启动时打过一行日志」
的东西加接口，是把日志问题变成契约问题。

## 3. 验证

单测 3 条（`ReleaseSchemaCheckTest`，mock `JdbcTemplate`）：

1. 读到 `[image_tag, kind]` → `state() == OK`、`columns()` 原样；
2. 读到 `[]`（索引不存在）→ `MISSING`，且 `alterStatement()` 就是那句可粘的 ALTER；
3. 读到 `[kind, image_tag]`（顺序反了）→ 也是 `MISSING`（顺序不对等于半条索引）。

IT 1 条（`ReleaseReportIntegrationTest`，真库）：按 `docs/sql/alert.sql` 建出来的表 →
`new ReleaseSchemaCheck(jdbcTemplate)` 是 `OK`；`DROP INDEX` 之后同一条构造 → `MISSING`；
`ALTER ... ADD KEY` 补回来 → `OK`。**必须 try/finally 补回索引**：`@BeforeEach` 只 `DELETE` 行、
不重建表，一条用例把索引 drop 掉，后面四十几条都会受影响（而且是「变慢」这种看不出来的影响）。

有效性实测：把 `INDEX_COLUMNS` 改成 `List.of("kind", "image_tag")` → 单测第 1、3 条红（真库那条也红）。
把「查不动」的 catch 去掉 → 换一张不存在的表让 `queryForList` 抛异常，服务上下文起不来（在单测里表现为异常逃出去）。

## 4. 没做什么

- **不在健康检查里降级**：`/actuator/health` 现在报的是「能不能服务请求」，索引缺失不影响正确性，
  只影响快慢。把性能问题做成 DOWN，会让编排层重启一个其实能用的实例。
- **不加指标**：一条只在启动时看一次的结论，做成 Gauge 就是一条永远不变的线；真要看，
  日志与管理端点已经够了。
- **不查列/表结构**：那是 migration 工具的事，这里只回答「那条索引在不在」。
