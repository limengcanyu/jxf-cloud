# 报告原文的地址：从「最近一条」到「就是这一份」

上一件给了 `GET /release/record?id=`，但 `release.sh` 上传完只打印
`/release/last?application=order-service` ——那是**最近一条**，不是**刚落库的这一条**。

差别不是洁癖。冒烟报告里的 `finishedAt` 是**报告体的时间**，不是到达时间：

- 补传（构建机断网后重跑 `--skip-rollout`，或者手工 `curl` 补一份两天前的报告），
  新行 `finished_at` 比库里那些还早，`/release/last` 按 `finished_at DESC` 取，**不会**取到它；
- 同一服务在两次发布之间有人另外补了一条，`/release/last` 给的是别人的。

于是「上传回执写着已进监控、点开却是另一个版本的报告」。这一件让回执自带坐标。

## 1. 服务端：写入回执带主键

**`POST /release/report`、`POST /release/rollback`** 的 `data` 多一个 `id`：

```json
{"code":"0","message":"ok","data":{"id":42,"application":"order-service","kind":"release", ... }}
```

- `id` 是 `ReleaseRecord` 的**第一个**字段（record 组件顺序 = JSON 字段顺序，稳定）；
- 取值来自 `GeneratedKeyHolder`：`INSERT` 用 `Statement.RETURN_GENERATED_KEYS`，
  落库后把主键填进返回记录；
- 驱动不给主键（极少见）时返回 `0`——调用方据此判断「没有精确坐标」，不许拿 0 去拼地址。

`COLUMNS` 因此也把 `id` 提到第一列，`findLatest` / `findLatestInWindow` / `findHistory` 共用一个常量，
原先为历史/详情单独加的 `HISTORY_COLUMNS` 随之删除（一份列表，少一处漂移）。

## 2. 脚本端：有坐标就用坐标

`upload_report` 成功后从回执里取 `"data":{"id":N`：

| 回执 | 打印 / 写进发布单 | `UPLOAD_STATE` |
| --- | --- | --- |
| 带 `id` | `${ALERT_URL}/release/record?id=N` | `已进监控（id=N）` |
| 没带 | `${ALERT_URL}/release/last?application=<app>` | `已进监控（回执没带 id，退回最近一条）` |

- 成功分支、**冒烟失败分支**、发布单（正文「报告原文：…」与步骤表）都用同一个 `REPORT_LINK`；
- 失败分支多打一行 `报告原文：<link>`：这条命令的用途就是「红了，点开看是哪几条」；
- 没进监控（没配 `--alert-url` / 上传失败 / 文件缺失）时 `REPORT_LINK` 保持空，
  发布单写 `报告原文：没进监控，只看本地文件`，**不写假链接**；
- `--dry-run` 走不到解析：只打印计划，`REPORT_LINK` 为空。

## 3. 口径

- **不让地址失效影响结论**：取 `id` 失败、回执格式变了、`sed` 没匹配上，统统退回 `/release/last`；
  上传本身是旁路动作，退出码只由冒烟与静默决定（这条没变）。
- **不为了拿 id 再发一次查询**：`/release/last` 的顺序键是 `finished_at`，正是上面说的那个坑；
  多一次请求既慢又不可能更准。
- **`id` 不进指标、不进告警**：它是行内坐标，做标签会把 series 打爆，也没有判据价值。
- **回执字段只加不改**：老调用方按字段名取值，多一个 `id` 不影响它们；脚本侧对「有没有 id」两种回执都吃得下。

## 4. 实现要点

- `ReleaseReportRepository.insert`：`PreparedStatementCreator` + `GeneratedKeyHolder`，返回 `long`；
  14 个参数逐个 `set`（占位符顺序与 `INSERT` 一致，改列顺序要同时改这里）。
- `ReleaseReportService`：`long id = repository.insert(write)`，再 `new ReleaseRecord(id, …)`；
  指标 `metrics.record(record)` 不看 `id`。
- `scripts/release.sh`：新增全局 `REPORT_LINK`；`upload_report` 用
  `sed -n 's/.*"data":{"id":\([0-9][0-9]*\).*/\1/p'` 取第一个数字；
  失败/成功分支与 `write_ticket` 共用它。**`$id` 后面跟全角括号必须写 `${id}`**，
  否则 bash 会把全角字符吃进变量名（`id： unbound variable`）。
- 自检：假 `curl` 按 `FAKE_REPORT_ID`（默认 42）返回带 id 的回执，`FAKE_REPORT_ID=""` 演「驱动不给主键」。

## 5. 按环境：退路也别指到另一个集群

`/release/last` 一开始只认 `application`。两个集群各发各的时，这条退路会把发布单指到另一台机器的记录上：

- staging 刚发完、prod 上一版是三小时前 —— staging 的单子点开**正好**是自己那条，看不出问题；
- prod 刚发完、staging 又发了一版 —— prod 的单子点开是 **staging 的报告**。链接在，指的是别人那一份，
  比没有链接更坏：值班会照着别人的断言去排障。

所以：

- `GET /release/last` 加可选 `environment`（校验口径与上报的 `environment` 相同：空白不过滤、超长/控制字符 400）；
  仓储 `findLatestDetail(app)` 扩一档，旧签名委托 `null`，两个条件都拼进同一条 `WHERE`，仍按
  `finished_at DESC, id DESC` 取第一条（补传的报告不会被误取，这条口径没变）。
- `release.sh` 的 `REPORT_LINK` 退路拼 `env_param`；读不到 context（`未知`）就不拼——拼了会永远 404，
  链接反而点不开。
- **筛完查不到就 404，不退回「全局最近一条」**：加 `environment` 这列之前的老记录是 `NULL`，
  按环境筛必然匹配不到；这时宁可让人知道自己这台机器没有记录，也不要给一份别的集群的报告。

`/release/record?id=` 那条路不受影响：主键是唯一的，本来就不分环境。

## 6. 验收清单

1. `ReleaseReportServiceTest`：`insert` 返回 42 → `record.id()==42`；回滚记录同理（43）。
2. `ReleaseReportIntegrationTest`：POST 回执里的 `id` 在库里查得到、就是刚落库那行，
   拿它能 `GET /release/record?id=` 取到同一份报告；回滚回执同样带 `id`。
3. `release.sh --self-check`：全绿/冒烟失败剧本断言打印了 `record?id=42` 且发布单带该地址；
   新剧本 13（`FAKE_REPORT_ID=""`）断言退回 `/release/last`、`UPLOAD_STATE` 写「回执没带 id」、
   stdout 与发布单里都**不出现** `record?id=`；自检 92 → **100** 条、十二 → **十三**种剧本。
4. `verify.sh --no-k8s` 全绿；`[docs]` 数字对账不变（本件不加 curl 示例）。
5. 文档同步：`docs/design/README.md` 索引、`release-record-detail.md` 的「回执不加 id」改为已加、
   `docs/runbook.md` 第 9 节、`README.md`、`TESTING.md`、`release-orchestration.md` 剧本数。
