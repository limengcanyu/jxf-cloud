# 跨服务时间口径排查（order / point / alert / reliable-message / user）

第 47 件只修了 `athena-stock-service` 一处：归档 cutoff 用 `Timestamp.from(Instant)`，而同一张表的行是 `LocalDateTime.now(Asia/Shanghai)` 写进去的，UTC 部署下 cutoff 早 8 小时。当时明确留了一句「order / point / alert 有没有同类问题未排查」。本文是那次排查的结果，也是后续修复的依据——**不是**一份「要不要统一到 UTC」的讨论，结论在 §2 已经给死。

## 1. 判据：一张表只能有一种口径

全仓时间列都是 `DATETIME` / `DATETIME(3)`（`docs/sql/*.sql`），没有一列是 `TIMESTAMP`。MySQL 的 `DATETIME` 不存时区，存的是字面量；Connector/J 在**不做换算**的情况下透传字面量，只有在处理 `java.sql.Timestamp` / `Instant` 时才按 **JVM 默认时区**折一次字面量（第 47 件实测：`mysql:8.4` + Connector/J 9.7.0，UTC JVM 下 `Timestamp.from(Instant)` 比 `LocalDateTime.now(Asia/Shanghai)` 早整整 8 小时）。

于是每张表实际有两种可用口径，二者单看都自洽：

- **墙钟体系 W**：写入 `LocalDateTime.now(Asia/Shanghai)`，比较也用 `LocalDateTime`。存的是北京墙钟，与 JVM 时区无关。
- **瞬时体系 I**：写入 `Timestamp.from(instant)`，比较也用 `Timestamp.from(instant)`，读取 `getTimestamp(...).toInstant()`。写入折进去、读取折回来，**只要读写都在同一个 JVM 时区里，结果与 JVM 时区无关**。

所以「用 W 还是用 I」不是问题，**同一张表上 W 和 I 混着用才是问题**。UTC 部署下两种折算差 8 小时，比较就整体偏移；`Asia/Shanghai` 部署下两者恰好相等，缺陷完全隐形——这也是它一直没被发现的原因。

## 2. 结论

| 模块 | 表 | 写入 | 比较 | 判定 |
| --- | --- | --- | --- | --- |
| stock | `stock_ledger` / `stock_deduct` / `stock_adjust` | W | W | 第 47 件已修 |
| order | `order_request` | W（`OrderServiceImpl:151`） | **I**（`OrderRequestArchiver:74` `Timestamp.from`） | **缺陷 D1** |
| point | `point_idempotency_conflict` | W（`PointIdempotencyConflictRepository:45`） | W（`PointConflictArchiver:54` `LocalDateTime.ofInstant(cutoff, ZONE)`） | 自洽 |
| point | 其余（流水 / 批次 / 调账） | W | W（读侧 `getTimestamp().toLocalDateTime()` 对称） | 自洽 |
| alert | `alert_event` / `alert_ack` / `alert_notify_retry` 主体（upsert、抢占） | I | I | 自洽 |
| alert | `alert_notify_retry` 死信清理 | I | **W**（`AlertNotifyRetryArchiver:60`） | **缺陷 D2** |
| alert | `alert_event` 保留期清理 | I | **W**（`AlertEventRetentionService:64`、`:78`） | **缺陷 D3** |
| alert | `alert_release_report` | I | I | 自洽 |
| reliable-message | `outbox` / `consumed_message` | I | I | 自洽 |
| user | `user_account` | DDL `DEFAULT CURRENT_TIMESTAMP` | — | 隐患 H1 |

point 值得单独记一笔：它的 `archiveOnce(Instant cutoff)` 签名看着和 stock 第 47 件改之前一模一样，但方法体第一行就 `LocalDateTime.ofInstant(cutoff, ZONE)` 折成北京墙钟再绑参，与写入同源，**没有缺陷**。光看签名或光看 scheduler 那一行 `Instant.now().minus(retention)` 会误判。

## 3. D1：order 的幂等表归档（少删）

`order_request.created_at` 由 `OrderServiceImpl` 写 `LocalDateTime.now(ZONE)`，北京墙钟；`OrderRequestArchiver.archiveOnce(Instant)` 用 `Timestamp.from(cutoff)` 比较。UTC 部署下比的值 = 瞬时按 UTC 折的字面量，比存的值早 8 小时 → cutoff 偏早 → **少删**：窗口（默认 30 天，见 [下单幂等表归档](order-request-archive.md)）外还多留 8 小时的行。方向与 stock 第 47 件完全一致，只是表不同。后果是幂等表比预期大一点，不丢数据。

## 4. D2 / D3：alert 的两处清理（多删）

alert 全服务走 I 体系：`AlertReceiptRepository`、`AlertNotifyRetryRepository` 的 upsert 和抢占都用 `timestamp(...)`（= `Timestamp.from`）绑参，读回用 `instant(rs, col)`（= `getTimestamp(...).toInstant()`），`ReleaseReportRepository` 同理。这条链路是对的。

但两处清理擅自折成了北京墙钟：

- `AlertNotifyRetryArchiver.purgeOnce`：`WHERE status = 'DEAD' AND updated_at < ?`，参数 `LocalDateTime.ofInstant(cutoff, ZONE)`；
- `AlertEventRetentionService.preview` / `purgeOnce`：`WHERE status = 'RESOLVED' AND received_at < ?`、孤儿 `ack_at < ?`，参数同为墙钟。

UTC 部署下存的是 UTC 墙钟、比的是北京墙钟 → cutoff 偏晚 8 小时 → **多删**：死信通知记录和已恢复的告警事件会提前 8 小时被清掉。**这是丢数据，和 D1 不是一个量级**，D2/D3 应当先修。

## 5. 为什么两个缺陷的修法方向相反

D1 是「W 表里混进 I」，D2/D3 是「I 表里混进 W」。所以：

- **order 照抄第 47 件**：把 `archiveOnce(Instant)` 改成 `archiveOnce(LocalDateTime)`，scheduler 传「业务时区的现在减去保留期」，让类型本身就是口径。
- **alert 反过来**：把两处 `LocalDateTime.ofInstant(cutoff, ZONE)` 改回 `Timestamp.from(cutoff)`，删掉那两个类里的 `ZONE` 常量。**不要**把 alert 改成墙钟体系——receipt 落库、重投抢占、释放报告、webhook 出站全是 I 体系，改一处等于要改二十几处，收益为零、回归面巨大。
- **point 不动**。已自洽，签名收口没有行为收益。
- **user 不立项**。`user_account.create_time` / `update_time` 是 DDL 默认值，全仓没有插入路径（`UserAccount.createTime` 只是实体字段），MySQL 服务器时区是 UTC 时这两个默认值就是 UTC 墙钟。等 user 服务真有了写入口再议，现在改 DDL 属于给未使用的表做设计。

## 6. 隐患 H1 的边界

`docs/sql/alert.sql` 里 `alert_release_report.received_at` 也有 `DEFAULT CURRENT_TIMESTAMP(3)`，但 `ReleaseReportRepository` 的 insert 显式绑了 `received_at`（第 18 个 `?`），默认值只是兜底、从不生效，所以不进缺陷清单。真正带默认值且没有写入路径的只有 user 的两列。

## 7. 测试计划

现有用例抓不到这三个缺陷：它们都造 `now()` 附近的行（`Instant.now().minus(retention).minus(1, DAYS)` 之类），cutoff 跟着一起偏，跨时区依然全绿。第 47 件的教训是同一个——所以每个缺陷都要补一条**毫秒级边界**用例：

- 固定一个 `LocalDateTime` 常量作 cutoff（不取 `now`），造 `cutoff - 1ms`、正好 `cutoff`、`cutoff + 1ms` 三行，断言 `WHERE ... < cutoff` 只删第一行；
- 分别在上海与 UTC 两个 JVM 时区下跑，结果必须相同。

变异（必须被杀）：

- D1：把 `LocalDateTime` 改回 `Timestamp.from(cutoff.atZone(ZONE).toInstant())` → UTC 下边界用例红（第 47 件 E3 已验证过同样手法）。
- D2/D3：把 `Timestamp.from(cutoff)` 改回 `LocalDateTime.ofInstant(cutoff, ZONE)` → UTC 下边界用例红。
- 反向对照：只跑上海时区三种变异**都必须是绿的**，否则说明用例只是碰巧依赖了别的差异。

## 8. 验收

- order：`mvn -o -pl :athena-order-service test`（111 条）在上海与 UTC 两个时区下条数与类名逐个一致。
- alert：`mvn -o -pl :athena-alert-service test`（269 条）同上。alert 用例多、起容器的类也多，跑完按第 47 件的口径清理容器。
- 全仓 `mvn -o verify` 收尾（980 条为起点，本文所述修复每项 +1 条）。

## 9. 明确不做

- 不改任何列类型为 `TIMESTAMP`（会引入会话时区依赖，比 `DATETIME` 更难推理）；
- 不迁移历史数据；
- 不把 alert 整体改成墙钟体系；
- 不给 user 加时间口径治理，不改它的 DDL 默认值；
- 不动 gateway / reliable-message（§2 已判自洽）；
- 不加 `athena.*.zone` 配置项——时区是常量，不是开关。

## 10. 落地顺序

D2/D3（丢数据）先做，D1 随后。两者都在各自服务内闭环，不共享代码：order 抽 `OrderTimes`，alert 删掉多余的 `ZONE` 折算式，都不做跨服务的公共时间工具类——两个体系并存是既成事实，硬抽一个公共类反而要求所有服务用同一种口径，那是另一件（更大、且没有收益的）事。

## 11. D2 / D3 的实测（2026-12-25）

改法：`AlertNotifyRetryArchiver.purgeOnce` 与 `AlertEventRetentionService.preview / purgeOnce` 里的 `LocalDateTime boundary = LocalDateTime.ofInstant(cutoff, ZONE)` 换成 `Timestamp boundary = Timestamp.from(cutoff)`，两个类的 `ZONE` 常量连同 `LocalDateTime` / `ZoneId` 的 import 一起删掉；`count(String, LocalDateTime)` 的签名跟着改成 `Timestamp`。`AlertEventRetentionController` 里那个 `ZONE` 是**展示**用的（把 cutoff 折成北京墙钟给人看），不是 SQL 参数，保留。

新增两条用例，写法与第 47 件的 `cutoffIsExactToMillisRegardlessOfJvmZone` 一致：cutoff 钉死在 `2026-06-01T00:00:00.500+08:00`（**不取 `now`**，否则换到 UTC 时 cutoff 跟着偏、用例永远绿），造 `cutoff-1ms` / 正好 `cutoff` / `cutoff+1ms` 三行，断言只有第一行被删——`<` 是严格小于，落在边界上的必须留。

有效性实测（两条变异，均只红一条、且只红在 UTC）：

| 变异 | 上海 | UTC |
| --- | --- | --- |
| A：`purgeOnce` 的 boundary 折回 `LocalDateTime.ofInstant(cutoff, 北京)` | 7 条全绿 | 红 1 条：`只有早 1 毫秒那条该删 ==> expected: <1> but was: <3>` |
| B：`purgeOnce` 的 boundary 折回墙钟（`preview` 保持 `Timestamp`） | 8 条全绿 | 红 1 条：同上 `expected: <1> but was: <3>` |

`<3>` 就是「多删 8 小时」的直接读数：UTC 下 cutoff 折成北京墙钟后比存进去的 UTC 墙钟晚 8 小时，三行全部落进窗口内。

全模块回归：**上海 271 条、UTC 271 条**（原 269 + 新增 2），按「测试类 + 条数」逐行 diff **19 个类无差异**。

两条坑：

- 这两条用例在**改动前也是绿的**（改动前的用例只造 `now()` 附近的行，cutoff 一起偏）。所以「改完两边都绿」不构成任何证明，必须靠变异把旧写法装回去、看 UTC 那一条会不会红。
- `AlertEventRetentionService` 的 `preview` 与 `purgeOnce` 共用同一个边界口径，但 `preview` 只数不删、断言落在 `purgeOnce` 上。变异 B 试过只改 `purgeOnce`：能抓到。反过来说，如果只改 `preview` 而漏掉 `purgeOnce`，这批用例抓不到——所以两处必须一起改，且不靠用例保证，靠「同一个 `boundary` 只算一次」的写法。

## 12. D1 的实测（2026-12-25）

改法与库存侧同型：新增 `OrderTimes`（`ZONE` / `now()` / `toLocal()`，与 `SpringCloudOrderServiceApplication` 同级），`OrderRequestArchiver.archiveOnce` 的参数从 `Instant` 收成 `LocalDateTime`、参数直接绑进 `?`（不再 `Timestamp.from`），`OrderRequestArchiveScheduler` 改 `OrderTimes.now().minus(retention)`，`OrderServiceImpl` 那份私有 `ZONE` 常量删掉、写入口径改用 `OrderTimes.now()`，测试里的 `ZONE` 与调用点一起跟随。

新增 4 条：`OrderTimesTest` 3 条（与 `StockTimesTest` 同构），`OrderRequestArchiveTest` 补 1 条 `cutoffIsExactToTheSecondRegardlessOfJvmZone`。

**这条用例按秒造，不按毫秒**：`order_request.created_at` 是 `DATETIME`（0 位小数），精度只到秒；`stock_ledger` / `alert_event` 是 `DATETIME(3)`，才有毫秒可比。cutoff 钉死在 `2026-06-01T00:00:00`（不取 `now`），造 `cutoff-1s` / 正好 `cutoff` / `cutoff+1s` 三行。

有效性实测（变异只红在 UTC，方向是「少删」）：

| 变异 | 上海 | UTC |
| --- | --- | --- |
| C：绑参改回 `Timestamp.from(cutoff.atZone(北京).toInstant())`（看起来完全正确的转换） | 14 条全绿 | 红 1 条：`只有早一秒那条该删 ==> expected: <1> but was: <0>` |

`<0>` 与 alert 那边的 `<3>` 正好相反：order 是 cutoff 被折早 8 小时、一行都删不掉（窗口外的行多留），alert 是 cutoff 被折晚 8 小时、三行全删（丢数据）。同一份「折错时区」的代码，落在哪个体系里，症状是相反的。

全模块回归：**上海 115 条、UTC 115 条**（原 111 + 4），16 个类逐行 diff 无差异。


