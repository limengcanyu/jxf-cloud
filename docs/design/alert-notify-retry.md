# 告警通知重投：发不出去不能就这么算了

> 状态：已开发并测过（第 14 节）。`athena-alert-service` 第十二件，接在[恢复通知](alert-notify-resolved.md)之后。

## 1. 问题

前两件把「响」和「好了」都推出去了，但发出动作是**一次性的**：`AlertWebhookNotifier#fire`
同步 POST，失败只记 `athena.alert.notify{result="failed"}` 和一行 `WARN`，然后这条通知就没了。

对端一次 30 秒的重启、一次网关抖动、一次 DNS 解析失败，值班就永远收不到那条消息。比「没收到响」
更糟的是**没收到恢复**：人看着群里最后一条是「5xx 超了」，会一直以为还在冒烟，直到自己去翻
`/alert/pending`。

告警已经落库，所以信息没丢——丢的是「推给的人」。这一件补的就是这一段。

## 2. 只补重投这一层

- 首发仍然同步发（`receive` 里当场发，延迟不增加），**成功就结束，一行都不写**；
- 首发失败才落一条待重投记录，由定时器按退避重发；
- 重发到上限进死信（`DEAD`），能查、能手工单条重投；
- 不做聚合、不做多通道扇出、不做优先级队列，也不改已有的报文结构与判定逻辑。

## 3. 表 `alert_notify_retry`

一行 = 一条**待重投或已死信**的通知。发成功的行直接删掉，表里长期只留下「还没发出去的」和
「发不出去的」，规模由失败量决定，不随告警总量增长。

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | `BIGINT` 自增 | 主键，重投/手工重投都按它定位 |
| `channel` | `VARCHAR(16)` | 现在恒为 `webhook`。留这一列是为了以后接第二个通道时不必重建表与唯一键 |
| `fingerprint` | `VARCHAR(64)` | 告警指纹 |
| `alert_name` | `VARCHAR(128)` | 告警名，排障时不 join 也能看 |
| `kind` | `VARCHAR(16)` | `firing` / `resolved`，与指标标签同一口径 |
| `starts_at` | `DATETIME(3)` | 本轮开始时间，与 `alert_event` 同义 |
| `payload` | `MEDIUMTEXT` | **首发时序列化好的报文字节**，重投原样发（见第 6 节） |
| `status` | `VARCHAR(16)` | `PENDING` / `DEAD` |
| `attempts` | `INT` | 已失败次数，含首发失败那一次 |
| `next_attempt_at` | `DATETIME(3)` | 下次可发时间，兼作抢占用的租约（见第 7 节） |
| `last_error` | `VARCHAR(512)` | 最近一次失败原因，截断存 |
| `created_at` | `DATETIME(3)` | 首发失败的时间 |
| `updated_at` | `DATETIME(3)` | 最近一次尝试的时间 |

唯一键 `uk_retry_target (channel, fingerprint, starts_at, kind)`：同一轮的同一种通知只会有一行。
重复入队走 `ON DUPLICATE KEY UPDATE payload = VALUES(payload), last_error = VALUES(last_error),
updated_at = VALUES(updated_at)`，**不动 `attempts` 与 `next_attempt_at`**——否则重复的
`FIRING` 报文会把它从退避里拽回来，甚至把已经 `DEAD` 的行复活成可发状态。

索引 `idx_retry_due (status, next_attempt_at)`：定时器每轮就这一条查询。

## 4. 退避与上限

`nextAttemptAt = now + min(initialDelay * multiplier^(attempts-1), maxDelay)`，`attempts` 从 1 起。

默认 `initial-delay=10s`、`multiplier=2`、`max-delay=5m`、`max-attempts=5`：

| 失败第几次 | 下次尝试 |
| --- | --- |
| 1 | +10s |
| 2 | +20s |
| 3 | +40s |
| 4 | +80s |
| 5 | 不再排，转 `DEAD` |

合计跨度约 2 分半。选这个量级是因为它要盖住「对端滚动重启」这种最常见的失败，又不至于让一条
过时的告警在半小时后突然冒出来吓人。上限 5 次：再多也只是把同一条消息重复扔给一个明确不收的对端。

指数用 `double` 算再取 `min`，溢出前就已被 `max-delay` 封顶；`multiplier <= 1` 或
`max-delay < initial-delay` 在构造期直接失败，不做静默纠正。

## 5. 入队时机

只在 `AlertWebhookNotifier#fire` 内部决定，`AlertReceiptService` 一行不改：

| 情况 | 行为 |
| --- | --- |
| `webhook.enabled=false` | 记 `skipped`，不入队（开关关着就是不想发，不是发失败） |
| 首发 2xx | 记 `sent`，不入队 |
| 首发失败（非 2xx / 超时 / 连接错 / 中断） | 记 `failed`，入队，记 `retry{result=queued}` |
| 重投 2xx | 删行，记 `retry{result=sent}` |
| 重投失败且未到上限 | `attempts+1`、写 `next_attempt_at` 与 `last_error`，记 `retry{result=failed}` |
| 重投失败且到上限 | 转 `DEAD`，记 `retry{result=exhausted}` |
| `retry.enabled=false` | 退回上一件的行为：失败只记 `failed`，不入队 |

**入队本身失败**（表没建、库抖）只记 `WARN` 与 `failed`，不让 `receive` 抛出去：
告警已经落库，为了一条发不出去的通知让 Alertmanager 重投整批，代价更大。

## 6. 重投发的是原文字节

`payload` 存的是首发时 `ObjectMapper` 序列化的结果，重投直接把这些字节发出去，**不重新序列化**：

- 配了 `secret` 时签名是 `HMAC(body)`。body 一变签名就变，对端无法判断「这是不是刚才那条的重发」，
  补发的去重也失效；
- 字段顺序、`null` 与否都保持首发时的样子，对端日志里两行可以直接对上。

报文结构不加字段（接入方已按现有字段解析）。「这是补发」通过 HTTP 头表达：
`X-Athena-Retry: <attempts>`，首发不带。头是可选的，忽略它的对端行为不变。

## 7. 调度与抢占

`alert-service` 目前是单副本（`deploy/kubernetes/50-monitor-services.yaml` 里 `replicas: 1`），
但代码不假设这一点：

- `AlertNotifyRetryScheduler implements SmartLifecycle`，单线程 `scheduleWithFixedDelay`，
  与仓库里其它定时器同一种写法（**不引入 `@EnableScheduling`**）；
- 每轮：`claimDue(now, batchSize)` 先用
  `UPDATE alert_notify_retry SET next_attempt_at = ? WHERE status='PENDING' AND next_attempt_at <= ? LIMIT ?`
  把到期行的 `next_attempt_at` 推到「现在 + claimLease（默认 60s）」并回读这批 id，再逐条发。
  两个实例同时扫，最多一个先把行抢走，另一个扫不到；即便同时抢到，最坏是**同一条发两次**，
  与 Alertmanager 自己的重投语义一致，可以接受；
- 成功删行；失败按第 4 节写新的 `next_attempt_at`（覆盖租约值），到上限转 `DEAD`；
- 单轮异常只记 `ERROR` 并计 `failed`，不让一次库抖把任务打死；
- 与手工触发（端点）用同一把 `roundLock` 串行，撞上时后来者拿到 `skipped`。

保留 `nextRunEpochMilli` / `lastSent` / `lastDead` / `inFlight` 读口，做法与
`PointConflictArchiveScheduler` 一致——端点能回答「下一轮什么时候跑」。

## 8. 指标

- `athena.alert.notify.retry{result=queued|sent|failed|exhausted|replayed}`（counter）
- `athena.alert.notify.retry.pending`（gauge，抓取时查库 `COUNT(*) WHERE status='PENDING'`，
  查库失败返回 `NaN`，与 `athena.alert.pending` 同一立场）
- 死信条数不进 gauge，走端点读数：`DEAD` 需要人看，不该被一条曲线糊过去。

## 9. 端点

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `GET` | `/alert/notify/retries` | 默认列 `PENDING`，`?status=dead` 列死信，`?limit=` 默认 50、上限 200 |
| `GET` | `/alert/notify/retries/summary` | `{pending, dead, maxAttempts, intervalSeconds, nextRunAt, lastSent, lastDead, inFlight}` |
| `POST` | `/alert/notify/retries/{id}/replay` | 死信改回 `PENDING`、`attempts=0`、`next_attempt_at=now`，记 `replayed`；不是 `DEAD` 的返回 code `409`，找不到 code `404`（HTTP 仍是 200，与仓库里其它接口一致） |
| `POST` | `/alert/notify/retries/run` | 手工跑一轮，返回本轮 `{skipped, sent, failed, dead}`（运维与测试都用它，不必等 15 秒） |

## 10. 配置

```yaml
athena:
  alert:
    notify:
      webhook:
        enabled: false        # 已有
      retry:
        enabled: true         # 关掉即退回「失败只记账」
        max-attempts: 5
        initial-delay: 10s
        multiplier: 2
        max-delay: 5m
        interval: 15s         # 扫描周期
        batch-size: 20        # 单轮最多发几条
        claim-lease: 60s      # 抢占租约，必须大于单条最长耗时（timeout）
```

构造期校验：`max-attempts >= 1`、`initial-delay > 0`、`multiplier > 1`、`max-delay >= initial-delay`、
`interval > 0`、`batch-size >= 1`、`claim-lease > webhook.timeout`。配错了启动即失败，与
`webhook` 现有做法一致。

## 11. 不做

- 不做通知聚合（同一批多条各自一条，与上一件一致）；
- 不做多通道扇出，`channel` 列只是留位；
- 不做死信自动过期清理：量由失败量决定，通常个位数，先让人看见；要清走
  `DELETE FROM alert_notify_retry WHERE status='DEAD' AND updated_at < ?` 手工一次；
- 不做优先级、不做「恢复优先于响」，队列是 FIFO（按 `next_attempt_at`）；
- 不改报文结构、不改 `shouldNotify` 的判定表；
- 不引入 `@EnableScheduling`、不引入延迟队列中间件。

## 12. 验证计划

单测（不起容器）：

| 用例 | 钉住什么 |
| --- | --- |
| `AlertNotifyRetryBackoffTest` | 10s → 20s → 40s → 80s 的指数；超过 `max-delay` 被 `5m` 封顶；`max-attempts` 那次判 `DEAD`（边界是 `>=` 不是 `>`） |
| `AlertNotifyRetrySchedulerTest` | 成功删行计 `sent`；失败写新的 `next_attempt_at` 且 `attempts+1`；到上限转 `DEAD` 计 `exhausted`；同一轮已有锁时返回 `skipped`；单轮抛异常不打死、`nextRunAt` 仍往后排 |

真库 IT（Testcontainers MySQL + 本地桩 HTTP 服务）：

| 用例 | 钉住什么 |
| --- | --- |
| 首发失败入队，`runOnce` 后对端恢复 → 行消失、`retry{sent}=1` | 重投链路打通 |
| 对端一直 500，连跑到上限 → 行 `status=DEAD`、`attempts=5`、`retry{exhausted}=1` | 上限与死信 |
| 同一轮同一种通知失败两次 → 表里仍只有一行、`attempts` 不被重复入队重置 | 唯一键 + 入队不重置退避 |
| `DEAD` 行 `replay` 后对端恢复 → 发出并删行、`retry{replayed}=1` | 手工重投 |
| `POST /replay` 对 `PENDING` 行返回 409、对不存在 id 返回 404 | 端点语义 |
| `GET /retries/summary` 的 `pending`/`dead` 与库一致 | 读口 |

变异（都要能被抓）：

1. 退避算成线性（`initial * attempts`）→ 单测红；
2. 上限判断用 `>` 而不是 `>=` → 期望 5 次实得 6 次，IT 红；
3. 重投时重新 `toJson(event)` 而不是发存下来的 `payload` → 签名不一致，IT 用同一 `secret` 校验签名时红。

## 13. 与前面两件的关系

- 第十件（出站通知）定的「失败只记账、不重试」，由本件收口；
- 第十一件（恢复通知）的判定表不变，恢复通知失败同样进队——两条通知在队列里按 `next_attempt_at` 排，
  没有「恢复必须晚于响」的额外保障：首发是同步的，正常顺序天然成立；补发时如果两条都积压，
  退避起点相同，先入队的先发；
- 落库与出站互不影响：出站再慢，`receive` 也只多等一次 `timeout`。

## 14. 已开发并测过

改动面：

- `docs/sql/alert.sql` 加 `alert_notify_retry`（唯一键 `uk_retry_target`、索引 `idx_retry_due`）；
- `AlertNotifyProperties` 加内部类 `Retry`（`enabled/max-attempts/initial-delay/multiplier/max-delay/interval/batch-size/claim-lease`），
  `application.yml` 补同名配置段；
- 新增 `AlertNotifyRetryRecord`（行）、`AlertNotifyRetryRepository`（入队/抢占/删行/排下一次/转死信/replay/计数）、
  `AlertNotifyRetryBackoff`（退避，`double` 比较后再取整，避开 `Math.pow` 溢出）、
  `AlertNotifyRetryService`（一轮的编排 + 各读口）、`AlertNotifyRetryScheduler`（`SmartLifecycle` + 单线程）、
  `AlertNotifyRetryController`（四个端点）；
- `AlertWebhookNotifier`：抽出 `send(body, attempts)`，失败按 `retry.enabled` 入队；报文序列化失败只记 `failed`（没有 payload 可入队）；
  补发带 `X-Athena-Retry`；
- `AlertReceiptMetrics` 加 `retry(result)`；
- `AlertNotifyConfiguration` 手工装配 notifier / service / scheduler。

测试（alert-service 216 → 240，24 条新增）：

| 用例 | 钉住什么 |
| --- | --- |
| `AlertNotifyRetryBackoffTest`（3） | 10s/20s/40s/80s/160s；`max-delay` 封顶；`attempts<1` 按第一次算 |
| `AlertNotifyRetrySchedulerTest`（9） | 成功删行；失败 `attempts+1` 且下次在将来；到上限转死信；边界 `>=`；撞锁跳过；整轮抛异常不打死且放锁；开关关着一轮不做；`status` 只认 pending/dead；计数来自一条 `GROUP BY` |
| `AlertNotifyRetryIntegrationTest`（7） | 首发失败入队（`attempts=1`）；到期重投成功即删且报文/签名与首发逐字相同、带 `X-Athena-Retry`；连败到上限 `DEAD`；重复入队不重置 `attempts`；死信 replay 后能发；replay 的 409/404；开关关着不入队 |
| `AlertWebhookNotifierTest`（9 → 14） | 失败入队（含下次时间在将来、错误里带 `HTTP 503`）；成功不入队；`retry.enabled=false` 不入队；首发不带补发头/补发带次数；四类重投参数配错在构造期抛 |

三条变异都被抓住：① 退避改线性 → 退避用例红（2 条）；
② 上限判断 `>=` 改 `>` → 边界用例红（期望 0 dead 实得 1）；
③ 重投时往报文尾部塞一个换行 → 「报文与签名和首发逐字相同」红。还原后模块 240 条全绿。

一个装配上的坑：`AlertNotifyProperties.Retry` 是配置对象的内部类，**不是独立 bean**。
第一版给 `AlertNotifyRetryService` 加 `@Service` 并构造器注入 `Retry`，整个上下文起不来
（`No qualifying bean of type AlertNotifyProperties$Retry`），三个 `@SpringBootTest` 连坐 65 个错误。
改成在 `AlertNotifyConfiguration` 里用 `@Bean` 手工 new（拿外层 `AlertNotifyProperties` 再取内层），
与 `AlertWebhookNotifier` 同一个套路。
