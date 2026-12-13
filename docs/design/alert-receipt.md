# 告警回执（谁接住了这条告警）

## 1. 要解决的问题

告警链路的现状是「规则 → Alertmanager → 聊天窗口里一条带手册链接的消息」。
能看见通知，但回答不了三个问题：

- 这条告警**现在还在响吗**，还是已经恢复了？（聊天窗口翻历史很痛苦）
- **有没有人接**？（没人回一句「在看」，谁也不知道是不是被漏了）
- 交接班时，**上一班还剩哪些没处理**？

这一件在 `athena-alert-service` 里加一张告警事件表 + 一个确认接口：
Alertmanager 在给聊天窗口发消息的同时，再把同一条 webhook 打给它记账；
值班的人处理完在页面上（或命令行）确认一条，未确认的告警就会浮出来。

## 2. 数据模型

`docs/sql/alert.sql`，两张表：

| 表 | 作用 | 关键约束 |
| --- | --- | --- |
| `alert_event` | 追加日志：每次 webhook 里每条 alert 落一行 | `uk_fingerprint_starts (fingerprint, starts_at)`：Alertmanager 会重复投递同一条，靠唯一键去重 |
| `alert_ack` | 每个 fingerprint 的最近一次确认 | 主键 `fingerprint`；带 `starts_at` 记住「确认的是哪一轮」 |

为什么用 `(fingerprint, starts_at)` 而不是 `fingerprint` 唯一：
同一个告警「响了 → 恢复 → 又响」是三轮，`fingerprint` 不变、`starts_at` 变。
只按 fingerprint 唯一会把历史覆盖掉，交接时看不出「这个毛病今天犯了几次」。

`alert_event.status` 只有 `FIRING` / `RESOLVED` 两个值，来自 Alertmanager payload 里的 `status`。
`RESOLVED` 事件复用同一条 `(fingerprint, starts_at)` 行（Alertmanager 的恢复通知带同一个 `startsAt`），
落库时用 `ON DUPLICATE KEY UPDATE` 把状态改成 `RESOLVED` 并补 `ends_at`。

## 3. 未确认的判定

一条告警算「未确认」，必须同时满足：

1. 它这个 fingerprint 的**最新一轮**是 `FIRING`（按 `MAX(starts_at)` 取）；
2. **没有**对应 `starts_at` 的确认（`alert_ack.starts_at < event.starts_at` 视为没确认）。

第 2 条是关键：确认过一次之后，同一个告警第二天又响（新的 `starts_at`），必须重新确认。
SQL 用 `LEFT JOIN alert_ack a ON a.fingerprint = e.fingerprint AND a.starts_at >= e.starts_at`，
join 不上才算未确认。

## 4. 接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `POST` | `/alertByAlertmanager` | Alertmanager webhook。**保留原名**（老配置不用改），行为从「只打日志」变成「落库 + 打点」。始终返回 200 文本 `alert ok`，数据库写失败才抛 500 让 Alertmanager 重投 |
| `POST` | `/alert/ack` | 确认。body：`{fingerprint, by, note}`；`by` 必填（谁在处理），`note` 可选 |
| `GET` | `/alert/pending` | 当前未确认的告警（按 `starts_at` 倒序） |
| `GET` | `/alert/events` | 最近事件，`since`（ISO-8601）+ `limit`（默认 50、上限 200），用于交接 |

响应统一 `Result`：`code=0` 成功；`400` 参数缺失；`404` 确认时找不到对应的 FIRING 事件。
`Result` 来自 `athena-common-core`（本模块新增这一个依赖，不带任何自动装配）。

各服务的 Alertmanager receiver 这样接（人看的和记账的同源，一条 webhook 两处消费）：

```yaml
receivers:
  - name: athena-critical
    msteams_configs:
      - webhook_url: https://example.com/hook/xxx
        title: '{{ template "athena.subject" . }}'
        text: '{{ template "athena.body" . }}'
    webhook_configs:
      - url: http://alert-service:8085/alertByAlertmanager   # 记账，失败会重投
        send_resolved: true
```

指标同时进「athena 运行时」看板的一行「告警回执」（见 [回执看板](alert-receipt-dashboard.md)）。

## 5. 指标与告警

| 指标 | 类型 | 标签 | 含义 |
| --- | --- | --- | --- |
| `athena_alert_event_total` | Counter | `status=firing|resolved|skipped|failed` | 收到的告警事件数；`skipped` 是缺 `fingerprint`/`alertname` 的脏数据，`failed` 是写库失败 |
| `athena_alert_ack_total` | Counter | — | 确认次数 |
| `athena_alert_pending` | Gauge | — | 当前未确认条数，取数时查库（异常时返回 NaN，不把 `/actuator/prometheus` 打挂） |

两条告警（`deploy/monitoring/prometheus/rules/athena-alert-receipt.yml`）：

- `AthenaAlertUnacknowledged`：`athena_alert_pending > 0` 持续 15 分钟——**有告警没人接**。
  15 分钟是「值班的人可能正在处理」的容忍窗口，再长就是真漏了。
- `AthenaAlertReceiptWriteFailed`：`increase(athena_alert_event_total{status="failed"}[10m]) > 0`——
  记账本身坏了。这条比「有告警没人接」更危险：记账坏了就再也判断不出谁漏了。

## 6. 测试

| 层 | 用例 |
| --- | --- |
| 单测 `AlertReceiptServiceTest`（10 例） | 缺 `fingerprint`/`alertname` 的告警被跳过且不写库；`resolved` 映射成 `RESOLVED` 并带 `endsAt`；写库异常先记 `failed` 再抛出；缺 `by` → 400；无 FIRING 事件 → 404；ack 记的是最近一轮的 `startsAt`；`limit` 收口 200/50；非法 `since` → 400 且不查库；空 payload 不碰库 |
| 集成 `AlertReceiptIntegrationTest`（8 例，Testcontainers MySQL + `@SpringBootTest(RANDOM_PORT)` + 真 HTTP） | ① firing 落 1 行、pending=1；② 重复投递仍是 1 行；③ ack 后 pending=0、重复 ack 只留一行；④ 同一 fingerprint 新一轮 firing → pending 又变 1；⑤ resolved 把同一行改成 `RESOLVED`、pending 变 0；⑥ ack 不存在的 fingerprint → `code=404`、缺 `by` → `400`；⑦ `GET /alert/events?limit=` 倒序且 `limit` 生效、`since` 过滤、非法 `since` → 400；⑧ 脏告警（缺 `fingerprint`）返回 `alert ok` 但库里 0 行 |

不覆盖「Alertmanager 真发通知」——那条链路由 `scripts/drill.sh alert-notify` 负责，这里只管记账。
集成用例里 `spring.kafka.listener.auto-startup=false`：回执链路不需要 Kafka，没必要为了跑测试再起一个 broker。

## 7. 明确不做的

- 不做「确认必须写原因」：值班时最贵的是时间，强制填原因会让人干脆不确认。
- 不做提醒（再发一条消息催确认）：催确认的消息本身也会被忽略，`AthenaAlertUnacknowledged` 交给告警链路。
- 不做告警事件归档：量级是「每天几十到几百行」，`alert_event` 加 `idx_received` 就够；真要清，按 `received_at` 手工删。
- 不解析 Grafana / SkyWalking 的老 webhook：那两个端点保留原样（只打日志），它们的字段结构与 Alertmanager 不同，
  硬塞进同一张表只会让 `fingerprint` 含义混乱。