# 告警出站通知：把「落库」接到真正会响的渠道上

> 状态：设计（未开发）。`athena-alert-service` 第十件。

## 1. 问题

`/alertByAlertmanager` 现在的行为是「落库 + 打点」：每条 alert 进 `alert_event`，值班的人再用
`/alert/ack` 确认。这条链路解决了「告警有没有人看」的记录问题，但**没有任何东西会主动通知人**——
`docs/design/README.md` 的「还没做的」里写着「通知没有真正的发送渠道（邮件/短信/webhook）」。

结果是：告警进了库，但没人盯 `/alert/pending` 的时候，它就一直躺着。

## 2. 只做一条最小的出站通道

不做邮件 / 短信 / 钉钉多套适配——那些是渠道矩阵，得有各自的重试与模板。这一件只做 **HTTP webhook**：
一个 URL、一个 JSON 体、一个可选签名头。所有 IM 机器人（钉钉、飞书、企业微信、Slack）都有 webhook 入站口，
接一层转换就能用；邮件/短信以后要加，是并列的第二、第三个实现，不是改这个。

## 3. 口径

| 项 | 决定 |
| --- | --- |
| 触发时机 | 只在**新事件**（同 `fingerprint` + `starts_at` 第一次进库）且状态为 `FIRING` 时发 |
| 重投 | Alertmanager 重投同一批 webhook 不再发——靠唯一键收敛，`upsertEvent` 前先查一次存在性 |
| 恢复 | `RESOLVED` 不发（第一版只做「响了通知」，恢复通知留到下一件） |
| 发送失败 | 只打 `WARN` + 计数，**仍然返回 200 给 Alertmanager**：告警已经落库，出站失败不该触发重投雪崩 |
| 超时 | 每请求独立超时（默认 3s），HTTP 客户端复用同一个 `HttpClient` |
| 签名 | 配了 `secret` 就在头里带 `X-Athena-Signature: sha256=<hex(HMAC-SHA256(body))>`；没配就不带 |

配置（前缀 `athena.alert.notify.webhook`）：

| 键 | 默认 | 说明 |
| --- | --- | --- |
| `enabled` | `false` | 默认关：出站是往外发请求，必须显式打开 |
| `url` | 空 | `enabled=true` 时必填，否则启动即失败（而不是运行时每条告警都发不出去） |
| `timeout` | `3s` | 必须为正；含连接与读取 |
| `secret` | 空 | HMAC 密钥；空白当没配 |

指标：`athena.alert.notify{channel=webhook,result=sent|failed|skipped}`。

- `sent`：HTTP 2xx；
- `failed`：超时、连接失败、非 2xx；
- `skipped`：开关关着、不是新事件、不是 `FIRING`——三类都算「这次没发」，但都不算错。

**为什么不把 `skipped` 再拆细**：它答的是「有多少告警没被推出去」，拆成三类会让看板上出现三条几乎恒为 0 的线；
真要区分，日志里带着原因。

## 4. 落点

- 新增 `receipt/AlertNotifyProperties`（`@ConfigurationProperties`，含 `enabled=true` 时的自校验）；
- 新增 `receipt/AlertWebhookNotifier`：拿 `HttpClient` + 序列化好的 JSON 发 POST，返回是否 2xx；
- `AlertReceiptMetrics` 加 `notify(result)`；
- `AlertReceiptRepository` 加 `boolean exists(fingerprint, startsAt)`；
- `AlertReceiptService#receive` 在 `upsertEvent` 之后判「新事件 + FIRING」再调 notifier。

`receive` 的返回体不变（`recorded` / `skipped` 语义仍是「这批判重了几条、跳过几条」），
出站结果**不**混进里面——它是副作用，不是回执的一部分。

## 5. 不做

- 不做恢复通知、不做重试队列（失败就丢一次，有 `athena.alert.notify{result=failed}` 可看）；
- 不做邮件 / 短信 / 每个 IM 各写一个适配器；
- 不做按 `severity` 过滤（第一版全发，过滤规则等真有噪音再说）；
- 不改 Alertmanager 的 receiver 配置、不改 `/alertByAlertmanager` 的路径与返回体。

## 6. 验证计划

1. `AlertWebhookNotifierTest`（本地 `com.sun.net.httpserver.HttpServer` 打桩，不起容器）：
   2xx 返回 `sent`；500 返回 `failed`；连不上返回 `failed`；超时返回 `failed`；
   有 `secret` 时签名头等于对 body 算的 HMAC，没 `secret` 时不带这个头。
2. `AlertNotifyPropertiesTest`：`enabled=true` 但 `url` 为空 → 构造期抛；`url` 不是 http(s) → 抛；
   `timeout` 非正 → 抛；`enabled=false` 时 `url` 空也不抛（默认关就该能起来）。
3. `AlertReceiptNotifyTest`（真库）：新 FIRING 事件发一次；同一批重投不再发；
   `RESOLVED` 不发；开关关着 `skipped` +1 且不发；发送失败时 `receive` 仍返回 recorded=1。