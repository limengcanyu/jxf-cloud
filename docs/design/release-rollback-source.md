# 回滚单上的「撤的是哪一版」

上一件把「发布会，后来被哪张回滚单滚掉了」补进了发布详情。反过来也缺：点开一张**回滚单**，
看到的是 `rolledBackTo`（滚回哪个版本）与一张发布单路径，但**没有说被撤掉的那一版是什么**——
而值班复盘第一句话往往是「从哪个版本撤回了哪个版本」。

现在要靠 `history?kind=release` 找「这张回滚单之前最近的一条发布」，再自己看它的 `imageTag`；
一旦补传过报告（`finished_at` 早于入库时间）或中间夹了几次发布，人工比对就会挑错行。

## 1. 规则

回滚详情（`ReleaseRecordDetail`）再加一个 `rolledBackFrom`：

| 情况 | `rolledBackFrom` |
| --- | --- |
| 这是一条 `kind=rollback`，之前同服务发过至少一版 | `{id, imageTag, revision, finishedAt}`，取**入库顺序上最近**的那条发布 |
| 之前同服务一条发布都没有（只有回滚单，比如库刚建好就手工 `curl` 了一张） | `null` |
| 这是 `kind=release` | 永远 `null`（发布不会「被撤」出这个字段，那是 `rolledBackBy` 的事） |

「最近」按 `id` 降序取，与上一件同源：`id` 是自增主键，入库顺序就是 id 顺序，走主键索引；
`finished_at` 会被补传打乱，不能用它排。

这里**不需要**「中间夹了别的回滚就作废」那种判断：`rollout undo` 撤的永远是最后一次 rollout，
而「最后一次 rollout」就是这张回滚单之前 id 最大的那条发布——不管中间有没有别的回滚。
（`A 发布 → 回滚 R1 → B 发布 → 回滚 R2`：R2 的 `rolledBackFrom` 是 B，R1 的是 A，各自都对。）

## 2. 为什么不是把整张发布记录嵌进来

`rolledBackFrom` 只给四个字段：`id`（想看那份报告就拿它 `GET /release/record?id=`）、
`imageTag`/`revision`（复盘要的两个版本号）、`finishedAt`（差多久撤的）。
整份 `ReleaseRecordDetail` 嵌进来会把 `reportJson` 一起带上——一张回滚单响应里塞进一份冒烟报告原文，
几十 KB 且没人要。

## 3. 实现要点

- 新类型 `ReleaseRollbackSource(long id, String imageTag, String revision, Instant finishedAt)`；
  `ReleaseRecordDetail` 在 `rolledBackBy` 之后插入 `rolledBackFrom`，同样加一个 `withRolledBackFrom(...)`。
- 仓储 `findReleaseBefore(application, rollbackId)`：一条 SQL，`kind='release'`、`id < ?`、
  `ORDER BY id DESC LIMIT 1`。
- 服务层的 `withRollbackRef` 改名 `withRollbackLinks`：发布补 `rolledBackBy`、回滚补 `rolledBackFrom`、
  其它都不查。三个出口（`detail(id)`、`detail(id, requestNo)`、`latest(...)`）不变。

## 4. 验收清单

1. `ReleaseReportServiceTest`：回滚详情带 `rolledBackFrom` 四个字段且只查 `findReleaseBefore`、
   不查 `findRollbackAfter`；发布详情反过来（不查 `findReleaseBefore`）；仓储为空就是 `null` 不抛。
2. `ReleaseReportIntegrationTest`：真库真 HTTP —— 带 `image`/`revision` 发一版，再回滚，
   取回滚单详情 `rolledBackFrom.imageTag`/`revision`/`id` 与那次发布一致；发布详情自己的 `rolledBackFrom` 为 `null`。
3. `verify.sh --no-k8s` 全绿；`[docs]` 数字对账不变。
4. 文档同步：`docs/design/README.md` 索引、`docs/runbook.md` 第 9 节、`README.md`、`TESTING.md`。
