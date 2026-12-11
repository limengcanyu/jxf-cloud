# 调账记录查询（point-service）

## 1. 目标

调账接口（[point-adjust.md](point-adjust.md)）写完之后，`point_adjust` 表里的记录只能靠 SQL 查：运营想知道「这个用户最近被谁调过账、调了多少、为什么」，得找 DBA。对账告警处理完之后要复盘，也缺一个能自查的入口。

这一件补一个只读查询接口，按账户倒序翻页。不写库、不聚合、不做导出。

## 2. 接口

```
GET /point/adjust?pointCode=U-1&limit=20&beforeId=123
```

| 参数 | 必填 | 约束 | 说明 |
| --- | --- | --- | --- |
| `pointCode` | 是 | 1~64 | 积分账户 |
| `limit` | 否 | 1~100，缺省 20 | 单页条数，越界返回 400，不静默截断 |
| `beforeId` | 否 | 正整数 | 键集游标：只返回 `id < beforeId` 的记录 |

响应 `data` 为 `PointAdjustSummary`：`pointCode`、`adjusts`（数组）、`hasMore`。

单条 `PointAdjustView`：`id`、`adjustNo`、`count`、`balanceBefore`、`balanceAfter`、`reason`、`operator`、`createdAt`（`yyyy-MM-dd HH:mm:ss.SSS`，与流水查询同一格式）。

`id` 必须回给调用方：它就是下一页的 `beforeId`，不给 `id` 调用方无法翻页。

`hasMore` 的判定：多查一条（`limit + 1`），取到就说明还有下一页，返回前 `limit` 条并把 `hasMore` 置真。不用 `COUNT(*)`——审计表只增不减，全表计数只会越来越慢，而前端只需要知道「还有没有」。

## 3. 为什么用键集分页

`LIMIT offset, size` 在审计表上是错的选择：

- 表只增不减，`offset` 越大扫描越多，翻到第 100 页就是扫 2000 行只为丢 1999 行；
- 翻页期间有人调账（新记录 id 更大，插在最前面），`offset` 分页会让同一批记录在两页里重复出现，或者整条漏掉。对账复盘最怕的就是「漏看一条」。

`id` 是自增主键，天然有序且唯一，`WHERE point_code = ? AND id < ? ORDER BY id DESC LIMIT ?` 的条件可以全部走索引，翻到底也是同样代价。

## 4. 索引

需要 `(point_code, id)` 有序扫描。`point_adjust` 现有索引是 `idx_point_code_created(point_code, created_at)`，第二列是时间，无法满足按 `id` 排序。

因此加：

```sql
KEY idx_point_code_id (point_code, id)
```

`id` 是主键，InnoDB 的二级索引叶子节点本来就带主键，所以这个索引实际只存 `point_code` 的键值 + 隐含主键，体积很小。

迁移注意：`point_adjust` 是本次迭代新增的表，`docs/sql/point.sql` 里直接写进 `CREATE TABLE` 即可；若有环境已经按旧版建过表，需要手工执行一次 `ALTER TABLE point_adjust ADD KEY idx_point_code_id (point_code, id)`。

## 5. 与调账接口共用开关

查询挂在同一个 `PointAdjustController` 上，因此同样受 `athena.point.adjust.enabled` 控制，默认 404。

理由：查的是「谁动过钱」的记录，和调账本身是同一种敏感度。单独给查询开一个开关，等于告诉别人「接口关了但数据还能看」，反而多一个要维护的状态。

## 6. 错误处理

校验全部在 service 层，controller 三个参数都声明为可选，缺参也返回 `Result` 形状的错误体：

- `pointCode` 空或超 64：400；
- `limit` < 1 或 > 100：400；
- `beforeId` ≤ 0：400。

## 7. 测试与验收

| 测试类 | 覆盖点 |
| --- | --- |
| `PointAdjustQueryTest`（不起容器） | 空/超长 `pointCode`、`limit` 为 0/101、`beforeId` 为 0 都是 400；默认 limit 20 |
| `PointAdjustQueryIntegrationTest`（真实 MySQL + Tomcat） | 三笔调账倒序返回、`limit=2` 只要最新两条并 `hasMore=true`、用 `beforeId` 翻第二页且不重复、未知账户返回空列表且 `hasMore=false`、`createdAt` 格式 |

验收标准：

1. 三笔调账后按 `id` 倒序返回，字段与审计表一致。
2. 用 `beforeId` 翻页时两页无重复、无遗漏。
3. 不存在的账户返回空数组 + `hasMore=false`，不是 404。
4. 全量 `mvn -B -Pexamples,extensions clean install` 通过。

## 8. 不做的事

- 导出（CSV / Excel）：数据量到需要导出时，应该进审计平台而不是加一个下载接口。
- 时间范围筛选、按 `operator` 查：会引入额外索引与查询组合，先按账户查，够用再说。
- 返回总数：见第 2 节，全表计数只会越来越慢。
- 跨账户的全局流水视图：这是审计平台的事，不是积分服务的接口。
