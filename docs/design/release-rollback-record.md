# 回滚也进监控：`POST /release/rollback` + `release_record.kind`

## 1. 为什么做

`release.sh --rollback` 让回滚变成一条命令，但回滚做完之后监控里什么都没变：
`athena_release_smoke_ok` 还是 0、`athena_release_finished_timestamp` 还是那次失败的冒烟，
于是 `AthenaReleaseRollbackOverdue` 会继续按「没人回滚」的口气叫人——明明已经撤了。

告警口径要能区分两件事：

- **这个版本好不好**：`smoke_ok` 说，回滚不会也不能改变它（撤下去不等于它通过了冒烟）；
- **有没有人处理**：最近一次动作（发布或回滚）发生在什么时候。只有后者能回答「静默到期了还没人管吗」。

所以这一件做三件事：记录里加 `kind`、回滚也能落一条记录、超时告警多认一个「回滚时间」。

## 2. 表与接口

`release_record` 加一列（默认值让存量行自然算作发布记录，不用回填）：

```sql
kind VARCHAR(16) NOT NULL DEFAULT 'release' COMMENT '记录类型：release 发布冒烟 / rollback 回滚收尾'
```

```
POST /release/rollback?application=<服务>&ticketPath=<回滚单路径>&rolledBackTo=<版本号或 revision>
```

- 三个参数都可选之外只有一个必填：`application`；校验与 `/release/report` 同一套（服务名格式、`ticketPath` ≤512 且无控制字符）。
- `rolledBackTo` 只用来留痕（revision 号或镜像 tag），≤128、无控制字符；它不进指标标签，也不会被当作 PromQL 维度。
- 没有请求体：回滚没有冒烟报告可传。落库一行 `kind='rollback'`、`smoke_ok=1`（动作已执行）、`passed=failed=0`、
  `report_json` 只有 `{"kind":"rollback","rolledBackTo":"41"}`。
- 返回值与 `/release/report` 一致（`Result` 包一层记录）；HTTP 恒 200，业务码 `"0"` / `"400"`。
- 回滚记录也出现在 `/release/last` 与 `/release/history` 里，带 `kind` 字段，一眼看出「这条是发还是撤」。

## 3. 指标与告警

新增一条 Gauge（`ReleaseReportMetrics`）：

| 指标 | 含义 |
| --- | --- |
| `athena_release_rollback_timestamp{service}` | 最近一次回滚收尾时间（epoch 秒） |

`AthenaReleaseRollbackOverdue` 加一个 `unless`：**回滚时间比失败发布时间更晚**就不报。

```promql
(max by (service) (athena_release_smoke_ok) == 0)
  and on (service)
(time() - max by (service) (athena_release_finished_timestamp) > 1800)
  unless on (service)
(athena_release_rollback_timestamp > on (service) athena_release_finished_timestamp)
```

- 用「时间比较」而不是「有没有回滚过」：上一轮回滚留下的时间戳不该替这一轮失败背书。反例写在用例 5 里。
- 回滚之后 `AthenaReleaseSmokeFailed` 继续响，这是**故意的**：`smoke_ok` 仍为 0，那个版本确实没过冒烟，
  要再发一版通过的报告才消。两条告警分工：一条盯「版本坏」，一条盯「没人管」。

### 顺手修掉的指标名漂移

写这次用例时发现：代码里 Gauge 名是 `athena.release.finished.timestamp`，Micrometer 只给 Timer/Summary 加 `_seconds`，
真实导出的名字是 **`athena_release_finished_timestamp`**；但规则、面板、文档里全写成 `..._timestamp_seconds`——
PromQL 里不存在的指标名不会报错，只会永远匹配不到，等于 `AthenaReleaseRollbackOverdue` 从上线起就不会触发。
这次统一改成真实名字（规则 1 处、promtool 用例 3 处、看板 1 处、文档 3 处），规则文件头也写清「Gauge 不带单位后缀」。

## 4. `release.sh` 侧

- 新增 `--rolled-back-to <版本>`，只影响上报的参数；
- 回滚三步成功后，若配了 `--alert-url`（或 `ALERT_SERVICE_URL`），`POST /release/rollback`，
  `ticketPath` 与 `rolledBackTo` 都做 URL 编码；上传失败只打 `[warn]`，**不改变回滚结论**（与冒烟报告一致）；
- `--dry-run` 只打印将执行的 POST，不发、不写单；
- 回滚单里「报告上传」一栏现在会写「已进监控（POST /release/rollback）」或失败原因。

## 5. 验收

- 单测（`ReleaseReportServiceTest`）：回滚记录 kind/计数/`reportJson`；`application` 必填、`rolledBackTo` 超长与含换行 400、可空。
- 集成（`ReleaseReportIntegrationTest`，真实 MySQL）：回滚落库 `kind='rollback'`、`/release/last` 能查到、回滚 Gauge 有值而
  `smoke_ok` **仍是 0**；`/release/history` 发布与回滚交替时 `kind` 正确且倒序；非法参数 400 不落库。
- promtool（`release-rollback-overdue.test.yml`）：五组用例——超 30 分钟要报、才 10 分钟不报、发过新版不报、
  **回滚晚于失败不报**、**回滚早于失败仍要报**（`SUCCESS`）。
- `release.sh --self-check`：回滚剧本加 5 条断言（POST `/release/rollback`、带 `rolledBackTo`、带 `ticketPath`、
  不打 `/release/report`、回滚单记上传回执），自检 37 → **42**。
