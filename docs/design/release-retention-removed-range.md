# 清理结果带上「这次删掉的时间段」

## 1. 要解决的问题

`POST /release/retention/cleanup?confirm=true` 返回 `cutoff`、`wouldDelete`、`deleted` 三个数，看着够用，但 `cutoff` 是**闸门**不是**边界**：

```
cutoff = 2026-09-22（90 天前）   deleted = 37
```

看的人自然会读成「删掉了 9 月 22 日之前的数据」。可库里如果只有到 2026-08-01 的记录，这 37 行全在 8 月之前——9 月 22 日到 8 月 1 日之间一条都没删过。

后果很具体：复盘「为什么 8 月中旬的发布记录不见了」时，按 `cutoff` 去找方向是错的；反过来，改了 `olderThanDays` 之后 `deleted` 没变，也没法判断「是不是这一段本来就空」。

## 2. 做什么

`ReleaseRetentionCleanup` 多一个 `removed`：

```json
{
  "dryRun": false,
  "olderThanDays": 90,
  "cutoff": "2026-09-22T03:10:00Z",
  "wouldDelete": 2,
  "deleted": 2,
  "removed": { "oldest": "2026-08-01T09:00:00Z", "newest": "2026-08-01T09:00:03Z" },
  "applications": [ ... ]
}
```

- **预演也带上**：`dryRun=true` 时它就是「点了 confirm 会消失的那段」，比只报行数有用；
- 没有可删的行时两端是 `null`（`{"oldest":null,"newest":null}`），不是上一段的残值；
- 日志里同样打出来：`removed=2026-08-01T09:00:00Z~2026-08-01T09:00:03Z`。

## 3. 为什么必须是「删之前」取

删完就查不到了。实现顺序是 `summarize` → `removedRange` → `deleteOlderThan`，`removedRange` 的 SQL 条件与删除**完全一致**（同样 `finished_at < cutoff`、同样 `id NOT IN (每服务 MAX(id))`），所以它给出的就是要删/已删的那一段，不多不少。

单测用 Mockito 的 `InOrder` 钉住了这个顺序：先 `removedRange` 后 `deleteOlderThan`。顺序反了在真实库上表现是「区间永远是 null」——测试里能抓到，但更该在代码里写死。

`removedRange` 用 `MIN/MAX(finished_at)` 一次聚合查完，不拉明细行。

## 4. 与 `oldestFinishedAt` / `newestFinishedAt` 的区别

`/release/retention`（只读视图）也有最老/最新时间，但那是**全表**的，含未超期的行和每个服务被钉住的那一条。`removed` 只算「真会被删的」，两者不能互相顶替：

| 字段 | 范围 | 用途 |
| --- | --- | --- |
| `oldestFinishedAt` / `newestFinishedAt` | 全表（按 application 过滤后） | 「这服务的数据从哪天到哪天」 |
| `removed.oldest` / `removed.newest` | 只会被删掉的行 | 「这次清理动了哪一段」 |

被钉住的最新一条如果也超期，它不在这段里——这正是 `pinned` 的意义。

## 5. 验证

单测（`ReleaseRetentionServiceTest`，7 → 10 条）：

- 预演也给区间，且一次都不调 `deleteOlderThan`；
- 真删时区间来自删前快照，`deleted` 仍取 JDBC 影响行数（不是预演值）；
- 仓储返回 `null` 时兜成 `ReleaseRetentionRemoved.none()`，不 NPE。

IT（`ReleaseReportIntegrationTest.retentionAndCleanup`，真 MySQL + 真 HTTP，新增 4 条断言）：

- 预演响应里有 `"removed":{"oldest":"`（不是 null）；
- 真删响应里 `removed.oldest/newest` 能解析成 `Instant`，且 `oldest` 早于 90 天闸门；
- `newest` 与 `oldest` 相差不到一天（两条测试数据几乎同时写入，区间不该跨天）；
- 再跑一次清理（没有可删的了）→ `deleted=0` 且 `removed` 两端 `null`，不拿上一次的数。

有效性：把 `removedRange` 挪到 `deleteOlderThan` 之后 → 单测 `InOrder` 与 IT 的「区间不为 null」同时红；把 `removedRange` 的 `id NOT IN (...)` 去掉 → 区间会把被钉住的最新一条也算进来，IT 的「早于闸门」仍过、但 `newest` 会跑到闸门附近，「不跨天」那条红。