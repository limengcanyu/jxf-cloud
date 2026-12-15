# 最近一次发布：把冒烟报告接进告警服务

## 1. 为什么做

冒烟报告现在只落在构建机的 `logs/` 里。值班的人如果想回答「上次发布冒烟过没过」，
要么登构建机翻文件，要么问发版的人；监控侧完全不知道发布结果。

这一件把报告**推**给 alert-service：`release.sh` 冒烟跑完（不管过没过）POST 一份报告，
alert-service 存进 `release_record` 表、更新两个 Gauge、提供 `GET /release/last`。
监控面板和告警因此能直接引用「最近一次发布的结论」，不需要额外的人肉信息传递。

## 2. 接口

**`POST /release/report?application=order-service[&ticketPath=logs/release-order-service.md]`**

请求体就是 `smoke.sh --report` 写出的 JSON（字段见 [冒烟报告](smoke-report.md)），
额外要求 `application` 查询参数；`ticketPath` 可选，记发布单在哪（见 [发布单路径进监控](release-ticket-path.md)）。返回 `Result`，`data` 是落库后的记录。

校验（全部返回 `code=400`，HTTP 保持 200）：

| 情况 | 拒绝原因 |
| --- | --- |
| `application` 空 / 超过 128 / 含空白或斜杠 | 「只接受字母数字和 `._-`」——application 同时是 metric 标签，脏值会让序列泛滥 |
| body 空或超过 64 KB | 报告只装断言文本，64 KB 足够；不设上限等于给了个免鉴权的大字段写入点 |
| JSON 解析失败 / 缺 `ok` / 缺 `assertions.failed` | 缺这两个字段的报告无法判断结论，宁可拒收也不存半份 |
| `finishedAt` 不是 ISO-8601 | 时间轴是这份记录的主要用途，解析不了就不存 |
| `ticketPath` 超过 512 字符 / 含换行等控制字符 | 路径里出现换行只可能是拼错或注入；不校验文件是否存在（服务与构建机不同机） |

**`GET /release/last?application=order-service`**

`application` 可不传（全局最近一次）。没有记录返回 `code=404`；有则返回
`{application, startedAt, finishedAt, ok, requestNo, orderId, passed, failed, ticketPath, receivedAt}`。

## 3. 表

> 往回翻多个发布见 [发布记录历史](release-history.md)；`GET /release/last` 的返回体里带 `reportJson`（报告原文）。

```sql
CREATE TABLE IF NOT EXISTS release_record (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  application VARCHAR(128) NOT NULL,
  started_at DATETIME(3) NULL,
  finished_at DATETIME(3) NOT NULL,
  smoke_ok TINYINT(1) NOT NULL,
  request_no VARCHAR(128) NULL,
  order_id VARCHAR(64) NULL,
  passed INT NOT NULL,
  failed INT NOT NULL,
  report_json MEDIUMTEXT NULL,
  ticket_path VARCHAR(512) NULL,
  received_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY idx_release_app_finished (application, finished_at DESC),
  KEY idx_release_finished (finished_at DESC)
);
```

只追加、不更新：一次发布一条记录，历史保留用于「最近几次发布都怎么样」。不设清理任务——
一天发几次也只有几行，等真到需要分区再谈（和 `alert_event` 的结论一致：量级小，先不自动化删除）。

## 4. 指标与告警

| 指标 | 类型 | 含义 |
| --- | --- | --- |
| `athena_release_smoke_ok{service}` | Gauge | 最近一次冒烟的结论，1 通过 / 0 失败 |
| `athena_release_finished_timestamp{service}` | Gauge | 最近一次冒烟结束时间（epoch 秒），面板算「多久以前」 |
| `athena_release_rollback_timestamp{service}` | Gauge | 最近一次回滚收尾时间（epoch 秒），见[回滚也进监控](release-rollback-record.md) |

标签叫 `service` 不叫 `application`：alert-service 全局已经有 `management.metrics.tags.application`，
再用同名标签会和全局值冲突。启动时按 `application` 分组把最近一条灌进 Gauge（进程重启后不丢结论）；写入失败不影响记录落库。

告警 `AthenaReleaseSmokeFailed`：`max by (service) (athena_release_smoke_ok) == 0` 持续 10 分钟，warning。
10 分钟是留给「冒烟红→马上回滚→再发一版」的窗口：直接回滚并重新发布成功，这条不会响；
十分钟还挂着，说明这次发布确实停在坏版本上。

## 5. 脚本侧

`release.sh` 新增 `--alert-url <alert-service 地址>`（也可用 `ALERT_SERVICE_URL`）：
冒烟结束后把报告文件 `POST` 过去，成功/失败都传。上传失败**不改变发布结论**（结论由冒烟定），
只打一行 `[warn]`——但会在输出里明确「这份报告没进监控」，避免误以为面板上有。
`--dry-run` 不上传。`CURL` 可替换实现，供 `--self-check` 断言上传参数。
带 `--ticket` 时上传地址追加 `&ticketPath=<URL 编码后的路径>`；路径里有中文或空格也照原样落到 `ticket_path`。

## 6. 验收

解析用模块里已有的 fastjson2（`JSON.parseObject`）：Boot 4 自动装配的是 Jackson 3，alert-service 里没有 Jackson 2 的 `ObjectMapper` bean，再引一套只会多一个要维护的依赖。

- 单测：校验六类拒绝原因 + `ticketPath` 超长/控制字符、成功落库、`ticketPath` 原样进 `ReleaseRecordWrite`、无记录 404、Gauge 值；
- 集成（Testcontainers MySQL + 真 HTTP）：POST 报告 → GET 取回字段一致；两个 application → `/release/last` 取全局最新；超长 body 400；`ticketPath` 落库并在 `/release/last` 回显，不传为 `null`；
- `release.sh --self-check`：28 条断言，含「冒烟后用 `--data-binary @<报告>` 打到 `/release/report?application=order-service`」「冒烟失败也上传」「dry-run 只打印上传命令」；
- `./scripts/drill.sh release-report`：第八段演练 30 条断言，真起 MySQL + alert-service，把 `release.sh` 的冒烟换成桩跑「通过 / 失败」两遍；
- 面板：`athena-runtime.json` 加一行「最近发布」（结论 + 多久以前 + 「发布 / 回滚时间线」，见[时间线面板](release-timeline-panel.md)）；
- 规则：`athena-release.yml` 1 条，`runbook.md` 对应小节、`[runbook]`/`[alertmanager]` 通过。
