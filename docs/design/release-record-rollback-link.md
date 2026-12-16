# 发布记录的回滚关联

值班点开一份发布报告（`GET /release/record?id=` 或 `?requestNo=`），最想知道的一句话是：
**「这份后来被滚回去了吗？滚回哪个版本？」** 现在这句话得自己拼：记住这条的时间，再
`GET /release/history?application=<服务>&kind=rollback` 翻一遍，比时间、比镜像，还容易把
「别人那次发布被回滚」错认成自己这次。

## 1. 规则

详情响应（`ReleaseRecordDetail`）末尾补一个 `rolledBackBy`：

| 情况 | `rolledBackBy` |
| --- | --- |
| 这是一条 `kind=release`，之后同服务有回滚，且两者之间**没有新的发布** | `{id, finishedAt, rolledBackTo}` |
| 之后同服务有回滚，但中间又发过一版 | `null`——那次回滚滚的是后一版，不是这一份 |
| 这是 `kind=rollback` 自己 | 永远 `null`（回滚不会「被回滚」） |
| 之后没再回滚 | `null` |

`rolledBackTo` 从回滚记录的 `report_json` 里取（该字段只存在原文里，没有独立列）；原文没有这个键
（老记录、或回滚时没传 `--rolled-back-to`）时给 `null`，但 `id`/`finishedAt` 照给——
「被回滚过」和「滚回哪个版本不知道」是两件事，不能因为后者缺就假装前者没发生。

## 2. 为什么用 id 而不是时间

`release_record.id` 是自增主键，入库顺序就是 id 顺序；`received_at` 是应用侧 `Instant.now()`
写进去的，跟 id 同源。比较「谁在谁之后」用 id 就够，而且走主键索引；
用 `received_at` 得额外防同毫秒相等（`DATETIME(3)` 下两条记录撞毫秒完全可能），
"先比时间再比 id" 的写法在 SQL 里要展开成三段条件，读起来比 id 难得多。
补传（报告体里的 `finishedAt` 是旧的）也不受影响：问的是「什么时候写进来的」。

## 3. 为什么只在详情里给

`/release/history` 一页最多 50 条，每条都算一次「后面有没有回滚」就是 50 次额外查询，
而列表页要回答的是「连不连着红」，不是「这条后来滚没滚」。详情一次一条，两条查询都走
`(application, kind)` 与主键，代价可以忽略。

`/release/last` 返回的也是 `ReleaseRecordDetail`，所以它同样带这个字段——刚发完就回滚的场合，
`last` 上直接能看到。

## 4. 实现要点

- 新类型 `ReleaseRollbackRef(long id, Instant finishedAt, String rolledBackTo)`；
  `ReleaseRecordDetail` 在 `receivedAt` 与 `reportJson` 之间插入 `rolledBackBy`，并加
  `withRolledBackBy(...)` 复制一份（15 个分量的 record 逐字段重写太容易错位，收在类型自己身上）。
- 仓储 `findRollbackAfter(application, recordId)`：一条 SQL，`kind='rollback'`、`id > ?`、
  且 `NOT EXISTS` 一条 `kind='release'` 的 `id` 落在两者之间，按 id 升序取第一条。
- 服务在 `detail(...)` 与 `latest(...)` 出口统一调 `withRollbackRef(...)`；`kind != release` 直接跳过，
  不白查。
- 原文解析失败（理论上不会，写入时是自家拼的）当作「没有 `rolledBackTo`」，不让整条详情 500。

## 5. 验收清单

1. `ReleaseReportServiceTest`：发布记录后面有回滚 → `rolledBackBy` 三个字段都对；回滚记录自己 →
   `rolledBackBy` 为 null 且**不查** `findRollbackAfter`；仓储给空 → null 不抛；`rolledBackTo` 缺 →
   ref 在但该字段 null；原文不是合法 JSON → 同上不抛。
2. `ReleaseReportIntegrationTest`：真库真 HTTP —— 发一版 + 回滚，按发布那条的 `id` 取详情，
   `rolledBackBy.id` 等于回滚单的 `id`、`rolledBackTo` 与上传时一致；回滚单自己的详情是 null；
   「发布 A → 发布 B → 回滚」时 A 的 `rolledBackBy` 为 null、B 的指向那张回滚单。
3. `verify.sh --no-k8s` 全绿；`[docs]` 数字对账不变。
4. 文档同步：`docs/design/README.md` 索引、`docs/runbook.md` 第 9 节、`README.md`、`TESTING.md`。
