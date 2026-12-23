# 告警恢复通知：响了要推，好了也要推

> 状态：设计（未开发）。`athena-alert-service` 第十一件，接在[出站通知](alert-notify-webhook.md)之后。

## 1. 问题

上一件只在「首次响」时推一条。结果是：值班收到「5xx 超了」，等它恢复却没有任何消息，
只能自己回去看 `/alert/pending` 是不是已经空了。这不是告警该有的样子——**没有恢复通知的告警，
人永远不知道可以收工了**。

## 2. 只补「恢复」这一种，不引入新通道

同一个 webhook、同一个报文结构，只是 `status=RESOLVED` 并带上 `endsAt`。渠道配置、签名、失败处理全复用。

## 3. 什么算「恢复」

关键在「转换」而不是「状态」：

| 库里这一轮（`fingerprint` + `starts_at`）此前的状态 | 本次报文 | 推不推 |
| --- | --- | --- |
| 不存在 | `FIRING` | 推（=首次响，上一件的行为） |
| 不存在 | `RESOLVED` | **不推**：没人见过它响，推一条「已恢复」只会让人困惑 |
| `FIRING` | `RESOLVED` | 推（这是真正的「响了→好了」） |
| `RESOLVED` | `RESOLVED` | 不推（Alertmanager 重投恢复报文） |
| `RESOLVED` | `FIRING` | 推（同 `starts_at` 又被点亮，少见但可能，按「首次响」处理） |

## 4. 指标加一个 `kind` 标签

`athena.alert.notify{channel=webhook,kind=firing|resolved,result=sent|failed|skipped}`。

上一件只有 `result`，两种通知混在一个计数里，「今天恢复了几条」看不出来。加 `kind` 的理由是它把
「响了推几条」和「好了推几条」分开，且不需要第二个指标名。这是**破坏性的标签形状变更**，
但这条指标还没进任何看板与告警规则（`deploy/monitoring` 里没有引用），现在改成本最低；
一旦有人写过查询再改就得双写过渡。

## 5. 落点

- `AlertReceiptRepository#findStatus(fingerprint, startsAt)` 读「此前状态」（`exists` 改成它的派生物，避免两条 SQL）；
- `AlertReceiptService#receive`：`upsert` **之前**读旧状态，`upsert` 之后按第 3 节的表决定推不推；
- `AlertWebhookNotifier`：报文补 `endsAt`；从 `status` 推导 `kind` 标签，不新增入参；
- 渠道配置、签名、超时、失败处理一律不动。

## 6. 不做

- 不做「恢复也重试」、不做通知聚合（同一批多条各自发，与上一件一致）；
- 不做「静默期内不推」（静默是 Alertmanager 的事，它不投 webhook 我们就不推）；
- 不改报文字段名（已有接入方按 `alertname`/`status` 解析）。

## 7. 验证计划

1. `AlertWebhookNotifierTest` 补两条：`RESOLVED` 报文带 `endsAt`；`kind` 标签随 `status` 变化。
2. `AlertNotifyIntegrationTest` 补三条：`FIRING` → `RESOLVED` 推一条（`kind=resolved`）；再投一次不推；
   库里没有该轮 `FIRING` 时直接来的 `RESOLVED` 不推。
3. 现有 5 条断言同步加 `kind` 标签（它们的通知都是 `firing`）。

## 8. 已开发并测过

改动面：

- `AlertReceiptRepository#exists` 换成 `findStatus(fingerprint, startsAt)`（`Optional<String>`）：
  通知判定读的是「此前状态」，存在性只是它的派生物，一条 SQL 就够，不并排两条；
- `AlertReceiptService` 加 `shouldNotify(previous, current)`，在 `upsert` **之前**读旧状态；
  不推的那条记 `metrics.notify("webhook", kind(status), "skipped")`；
- `AlertWebhookNotifier` 报文补 `endsAt`，指标加 `kind`（由 `status` 推导，不给调用方多加参数）；
- `AlertReceiptMetrics#notify` 签名从 `(channel, result)` 变 `(channel, kind, result)`。

测试（alert-service 212 → 216）：

| 用例 | 钉住什么 |
| --- | --- |
| `AlertWebhookNotifierTest`（7 → 9） | 恢复报文 `status=RESOLVED` 且 `endsAt` 是给的时间；`kind=resolved` 的 `sent` 为 1、`kind=firing` 的 `sent` 仍为 0（不串类）；响了那条报文的 `endsAt` 是 JSON `null` 而不是字符串 `"null"` |
| `AlertNotifyIntegrationTest`（5 → 7） | 真库：`FIRING` → `RESOLVED` 推第二条且 `kind=resolved`；恢复报文重投不再推（`resolved/sent=1`、`resolved/skipped=1`）；「没见过它响就来的恢复」不推且记 `resolved/skipped` |
| 原有 5 条 | 断言全部补 `kind`（它们的通知都是 `firing`）；「恢复不发」那条改名成「没见过它响就来的恢复：不推」，语义更准 |

两条变异都被抓住：① 恢复分支恒 `true` → 「没见过它响就来的恢复」红（期望 0 实得 1）；
② 恢复分支恒 `false` → 「响了之后恢复」红（期望 2 实得 1）。还原后模块 216 条全绿。

一个顺序上的坑：`findStatus` 必须在 `upsertEvent` **之前**调。第一版写在 `upsert` 之后，
读到的是刚写进去的 `RESOLVED`，于是「响了→好了」永远被判成「已经好了」，恢复通知一条都发不出去。
`notifiesOnResolveTransition` 这条真库用例就是专门钉这个顺序的。
