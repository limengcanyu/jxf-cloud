# 按镜像查发布记录：该给哪一列建索引

相关代码：`docs/sql/alert.sql`（`release_record` 建表）、
`ReleaseReportRepository.findHistory(… image …)`、`ReleaseReportIntegrationTest`。

## 1. 问题

有两条读口按 `image_tag` 精确匹配，而表上的索引只有 `(application, finished_at DESC)`
与 `(finished_at DESC)`——都不以 `image_tag` 打头，所以这两条都是全表扫：

| 读口 | SQL 形状 | 谁在打 |
| --- | --- | --- |
| 横跳史 `?kind=rollback&image=<完整镜像>&limit=5` | `WHERE kind=? AND image_tag=? ORDER BY finished_at DESC LIMIT 5` | 回滚收尾、发布冒烟失败时的「若回滚」，**都不带 `application`** |
| 按镜像翻记录 `?image=<完整镜像>` | `WHERE image_tag=?`（可再叠 `application`/`kind`/时间窗） | 人查「这版什么时候发过」 |

第二条是人工查，慢一点能忍；第一条是热路径：每次回滚、每次冒烟失败各打一次，
而且它没有 `application` 条件，等于跨全表捞。

## 2. 先看这张表能长多大

发布记录的保留由 retention 兜着：默认 90 天窗口，超出阈值（5000 行）就在收尾时提示该清了
（见 [收尾提一句该清了](release-retention-prompt.md)）。按一个服务一天发 5 次、
90 天 450 行算，20 个服务是 9000 行——**这个量级上全表扫也只要几毫秒**。

所以这件事的收益不是「现在很慢」，而是：

- 那条读口是「出事时才打」的，出事的时候表往往也是最大的（连续发版、连续回滚）；
- 索引成本很低（见第 3 节的字节数），一次性付掉比等到不舒服了再改表省事；
- 更重要的是**把口径钉住**：这两条读口是「精确匹配完整镜像」，一旦有人把它改成 `LIKE '%…%'`
  就再也走不了索引——第 5 节的 IT 会让这种改动现形。

这一步不写「省了多少毫秒」：没有实测的数字不写进文档，IT 里断言的是执行计划，不是时间。

## 3. 建哪一列

一条复合索引：

```sql
KEY idx_release_image (image_tag, kind)
```

为什么是这两列、这个顺序：

- **只给镜像**的那条：`image_tag` 是前缀等值，用得上；
- **kind + 镜像**的那条：两列都等值，复合索引不看顺序也能用；
- 为什么不把 `kind` 放第一列：`/release/history?image=` 允许不给 `kind`，以 `kind` 打头的索引
  在那条上完全用不上（最左前缀），而横跳史那侧只要两列都在索引里就够了；
- 长度：`image_tag` 是 `VARCHAR(512)`，utf8mb4 下 2048 字节，加 `kind` 的 64 字节共 2112，
  低于 InnoDB DYNAMIC 行格式 3072 字节的上限——不需要前缀索引。

**不加 `(application, kind, image_tag)`**：横跳史那条读口**故意不带 `application`**
（被打回次数是镜像的属性，见 [若回滚看横跳史](release-rollback-option-history.md) 第 6 节），
以 `application` 打头的索引对它没用。`?image=&application=` 那种组合确实存在，但它的行数
已经被 `application` 与时间窗限住，`(application, finished_at)` 已经够用。

`operator` / `environment` / `trigger_note` 仍然不建索引：这三个条件都是「值班的人自己选一个值」
（一个人、一个集群、一条 pipeline），选择性由人决定，不由数据决定；带 `application` 的那几条
读口已经被 `(application, finished_at)` 覆盖。

## 4. 上线怎么生效

`docs/sql/alert.sql` 里是 `CREATE TABLE IF NOT EXISTS`：**已有库不会因为改了脚本就自动加索引**。
现网按文档执行一次：

```sql
ALTER TABLE release_record ADD KEY idx_release_image (image_tag, kind);
```

这句不幂等（重复执行报 `Duplicate key name`），与建表语句不同——只跑一次，跑完用
`SHOW INDEX FROM release_record` 确认。新库直接建表就带上。

## 5. 验证（IT，Testcontainers MySQL 8.4，真读 `docs/sql/alert.sql`）

三条断言，都在 `ReleaseReportIntegrationTest` 里（复用既有容器，不新起一个）：

1. **索引在、顺序对**：`information_schema.STATISTICS` 里 `release_record.idx_release_image`
   存在，`SEQ_IN_INDEX` 1 是 `image_tag`、2 是 `kind`。
   顺序写反了两条查询也都能跑，但「只给镜像」那条就用不上——所以钉住顺序。
2. **横跳史走索引**：造 2000 条 `release` + 100 条 `rollback`（真实比例：回滚远少于发布，
   每个镜像各不相同），`EXPLAIN` 横跳史那条 SQL → `key = idx_release_image`、`type = ref`。
   规模刻意压到两千行：MySQL 认的是「等值命中一行」，不是「表很大」；第一版造了两万行，
   一次 `batchUpdate` 把本机 MySQL 容器顶死（Docker 只有 16 GB、常驻二十多个容器），
   后面十五条用例连带报 `CannotGetJdbcConnection`——看着像功能坏了，其实是我自己的测试把它压死了。
3. **只给镜像也走索引**：同一批数据里 `EXPLAIN` `WHERE image_tag=?` → 同样 `key = idx_release_image`。

**不在只有几行的表上断言执行计划**：MySQL 在小表上会判全表扫更便宜（`type=ALL, key=NULL`），
那种断言写出来就是给自己找假红。所以第 2、3 条必须先造够数据。

有效性实测：把 `KEY idx_release_image` 从 `alert.sql` 删掉 → 三条全红（索引不存在、
两次 `type=ALL`）。还原后 IT 全绿。

## 6. 没做什么

- **不加 `FORCE INDEX`**：那会把优化器的判断固定成代码里的判断，统计信息变了也改不回来。
- **不做 `image_tag` 前缀索引**：等值匹配下前缀索引还要回表核对完整值，省下的空间对一张被
  retention 限住的表没有意义，却多一层「到底走没走索引」的不确定。
- **不改 `findImageRuns` / `findVersionRuns`**：它们按 `application` + 时间窗扫，已有的
  `(application, finished_at)` 正好覆盖，这两条不是按镜像找起点的。
