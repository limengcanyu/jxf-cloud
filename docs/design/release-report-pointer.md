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

## 5. 验收清单

1. `ReleaseReportServiceTest`：`insert` 返回 42 → `record.id()==42`；回滚记录同理（43）。
2. `ReleaseReportIntegrationTest`：POST 回执里的 `id` 在库里查得到、就是刚落库那行，
   拿它能 `GET /release/record?id=` 取到同一份报告；回滚回执同样带 `id`。
3. `release.sh --self-check`：全绿/冒烟失败剧本断言打印了 `record?id=42` 且发布单带该地址；
   新剧本 13（`FAKE_REPORT_ID=""`）断言退回 `/release/last`、`UPLOAD_STATE` 写「回执没带 id」、
   stdout 与发布单里都**不出现** `record?id=`；自检 92 → **100** 条、十二 → **十三**种剧本。
4. `verify.sh --no-k8s` 全绿；`[docs]` 数字对账不变（本件不加 curl 示例）。
5. 文档同步：`docs/design/README.md` 索引、`release-record-detail.md` 的「回执不加 id」改为已加、
   `docs/runbook.md` 第 9 节、`README.md`、`TESTING.md`、`release-orchestration.md` 剧本数。
