# 发布记录留存：表长了怎么办

## 1. 为什么做

`release_record` 从一开始就是「只追加、不自动清理」（见 [发布记录](release-record.md)、[发布统计](release-stats.md)）。
当时这么定是对的：发布记录是审计材料，谁在什么时候发了什么、冒烟过没过，被自动任务悄悄删掉比占空间更糟。

但「不自动清」不等于「永远不看」。半年后这张表会攒成几千行，`report_json` 还是 MEDIUMTEXT，
而 `/release/history`、`/release/stats` 的时间窗都封在 30 天——**30 天以前的行谁也不会通过接口读到，只是占了空间**。

这一件补两件事，都不碰「不自动清理」这个决定：

1. `GET /release/retention`：只读，告诉你每个服务有多少行、最老/最新一条是哪天、超过 N 天的有多少行。
2. `POST /release/retention/cleanup`：**默认只预演**，要显式 `confirm=true` 才真的删，且只删超过 N 天的行。

## 2. 接口

### 2.1 容量视图

**`GET /release/retention?olderThanDays=90`**（可加 `&application=order-service`）

| 参数 | 取值 | 不传 / 越界 |
| --- | --- | --- |
| `application` | 服务名，规则同其它发布接口（`[A-Za-z0-9._-]+`，≤128） | 不传 = 所有服务 |
| `olderThanDays` | 正整数，≥30，>3650 夹到 3650 | 不传用默认 **90**；`<=0` 或 `<30` 一律 400 |

```json
{"code":"0","message":"ok","data":{
  "olderThanDays":90,"cutoff":"2026-09-16T08:00:00Z",
  "total":412,"older":38,"wouldDelete":37,"pinned":1,
  "oldestFinishedAt":"2026-03-02T10:11:00Z","newestFinishedAt":"2026-12-15T09:12:00Z",
  "applications":[
    {"application":"legacy-service","total":5,"older":5,"wouldDelete":4,
     "oldestFinishedAt":"2026-03-02T10:11:00Z","newestFinishedAt":"2026-05-01T02:00:00Z","pinned":true}
  ]}}
```

### 2.2 清理（预演 / 真删）

**`POST /release/retention/cleanup?olderThanDays=90[&application=][&confirm=true]`**，无请求体。

`confirm` 不传或 `false` = 预演，返回「会删多少」，库里一行不动；传 `true` 才执行。

```json
{"code":"0","message":"ok","data":{
  "dryRun":true,"olderThanDays":90,"cutoff":"2026-09-16T08:00:00Z",
  "wouldDelete":37,"deleted":0,
  "applications":[{"application":"legacy-service","total":5,"older":5,"wouldDelete":4,
    "oldestFinishedAt":"…","newestFinishedAt":"…","pinned":true}]}}
```

```bash
# 先看要删多少（不会动数据）
curl -s "$BASE/release/retention?olderThanDays=90" | python3 -m json.tool

# 预演一次清理（默认就是预演，和上面数字对得上）
curl -s -X POST "$BASE/release/retention/cleanup?olderThanDays=90" | python3 -m json.tool

# 确认无误后真删
curl -s -X POST "$BASE/release/retention/cleanup?olderThanDays=90&confirm=true" | python3 -m json.tool
```

## 3. 规则（写死）

- **每个服务的最新一条永远不删**，哪怕它也早于 cutoff。理由：
  `/release/last` 靠它，进程重启后回填 `athena_release_smoke_ok` / `athena_release_finished_timestamp`
  / `athena_release_rollback_timestamp` 三个 Gauge 也靠它（`findLatestPerApplication`）。
  删干净会让「最近一次发布」变 404、重启后指标凭空消失——那比多留一行贵得多。
  这类「最新一条也被钉住」的服务在响应里标 `pinned: true`。
- **只删 `finished_at < cutoff`**：`finished_at` 是用户侧冒烟结束时间，也是所有查询的排序/过滤列，
  带索引（`idx_release_finished`）；`received_at` 是入库时间，和「多久以前的记录」不等价。
- **下限 30 天**：`olderThanDays < 30` 直接 400。这个参数是删除的手，取小了就是「删掉上个迭代的证据」，
  宁可让人重敲一遍也别默认生效。
- **`wouldDelete` 已经扣掉被钉住的那一行**：`older` 是「超过 N 天的行数」，`wouldDelete` 是「真删时会消失的行数」，
  两者差分就是各服务被留住的最新一条。预演和真删用同一个算法，所以预演数字就是真删数字。
- **不删就不碰**：预演只跑一条聚合查询，不写库、不打日志。

## 4. 实现要点

- 一条聚合语句同时喂两个接口：
  `SELECT application, COUNT(*) AS total, SUM(finished_at < ?) AS older, MIN(finished_at), MAX(finished_at) … GROUP BY application ORDER BY application`。
  `pinned` 在服务层按 `newestFinishedAt < cutoff` 判定，`wouldDelete` 按 `pinned ? total - 1 : older` 算。
- 删除是一条语句，靠子查询钉住每个服务的最新一行：

  ```sql
  DELETE FROM release_record
   WHERE finished_at < ?
     AND id NOT IN (SELECT id FROM (SELECT MAX(id) AS id FROM release_record GROUP BY application) keep)
  ```

  子查询再套一层派生表，是为了绕开 MySQL「不能在 DELETE 的子查询里引用同一张表」的限制。
- 删除量以 JDBC 返回的影响行数为准（`deleted`），不信自己算的 `wouldDelete`——
  预演到真删之间可能刚好又推进来一条记录。
- 真删时打一条 `warn` 日志（`deleted`、`olderThanDays`、`application`），审计留痕在日志里而不是表里。
- 不加新指标、不做定时任务：清理是运维动作，不是业务指标；「不自动清理」的决定不变。

## 5. 不做

- 不做定时清理任务：与「发布记录只追加、不自动清理」的既定决定冲突。要清就人来按一次。
- 不删 `report_json` 留空壳行：只留半条记录比删掉更容易误导——`/release/history` 会照样列出它，
  点进去却没有报告原文。
- 不加「按 `kind` 只删回滚单」：回滚单是最短的审计链，恰好最不该先删。
- 不做软删除 / `deleted_at`：这张表的价值在「原始记录」，软删除只会让查询全都得补条件。
- 不把行数做成 Gauge：表小、变化慢，按需查即可；做成指标会诱使人为告警阈值争论。

## 6. 验收

- 单测：`olderThanDays` 的 null=90、`<30` 400、`>3650` 夹断；`pinned` 判定与 `wouldDelete` 扣减；
  预演不调删除、`confirm=true` 才调；`deleted` 取 JDBC 影响行数而不是预演值；非法服务名 400。
- 集成测试（真实 MySQL）：两服务各插「100 天前 + 今天」的行；`GET /release/retention` 数字对得上；
  预演后库里行数不变；`confirm=true` 后只少掉超期行、每个服务的最新一条还在；`olderThanDays=7` 400。
- 手册 `[runbook]` 加两条 curl（视图 + 预演），计数 21 → 23。
