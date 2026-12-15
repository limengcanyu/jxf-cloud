# 发布记录历史：连着三次红才算真有问题

## 1. 为什么做

[最近一次发布](release-record.md) 只回答「上一次过没过」。真值班时会追问下一句：
**「这是连续第几次红了？」**——一次红可能是环境抖动，连着三次红基本就是坏版本在往前滚。
`release_record` 表本来就只追加、按 `(application, finished_at DESC)` 建了索引，
差的只是一个能往回翻几个的接口。

这一件加 `GET /release/history?application=&limit=`，并把 `/release/last` 补上报告原文
（之前只回字段、不回 `reportJson`，手册却让人「看 reportJson 定位」，对不上）。

## 2. 接口

**`GET /release/history?application=order-service&limit=10`**

- `application` 可不传：不传就是所有服务的混排（按结束时间倒序）。
- `limit` 默认 10、上限 50；`limit<=0` 或非数字按默认值处理（与 `/alert/events`、`/alert/pending` 一致，不报错）。
- 返回 `Result`，`data` 是**摘要列表**（不含 `reportJson`，一页十份报告原文会把响应撑到几百 KB）：

```json
{"code":"0","message":"ok","data":[
  {"application":"order-service","finishedAt":"2026-12-14T03:00:00Z","ok":false,
   "requestNo":"smoke-12","orderId":"9001","passed":9,"failed":2,
   "ticketPath":"logs/release-order-service.md","receivedAt":"2026-12-14T03:00:01Z"}
]}
```

- 摘要里带 `ticketPath`（可有可无）：一次就能看全「最近几次各自的发布单在哪」，不用逐个查 `/release/last`。
- 一条都没有时返回 `code=0` + 空数组，**不是 404**：问「历史上有没有」和问「最近一次是什么」是两件事，
  空列表本身就是答案。`/release/last` 保持 404（那里「没有」确实是异常状态）。

**`GET /release/last` 的变化**

返回体在原有字段上补 `reportJson`（报告原文，落库时那份）。看「最近一次为什么红」不用再去构建机翻 `logs/`。

## 3. 后续：按类型与时间窗过滤

只有 `application` + `limit` 时，「这个服务撤过几次」「这周发过几次」都得靠人筛。
后面补了两个可选条件 `kind` / `sinceHours`，见 [发布记录的过滤](release-history-filter.md)。

## 4. 实现要点

- 仓储加 `findHistory(application, limit)`：`ORDER BY finished_at DESC, id DESC LIMIT ?`，
  走 `idx_release_app_finished`；application 为空时走 `idx_release_finished`。
  `finished_at` 相同（同一秒两条）时用 `id` 兜底，保证顺序稳定、不出现「翻页重复」。
- Service 侧 `clamp(limit)`：默认 10、上限 50；`application` 仍走 `requireApplication` 同一套正则校验，
  脏值 400 而不是拿来当 SQL 参数（虽然参数化了，但脏值本身应该早点拒掉）。
- 摘要用独立 record（`ReleaseHistoryItem`），不复用 `ReleaseRecord`：
  以后给摘要加字段（比如 `durationMs`）不该连带改「最近一次」的返回结构。
- 不加新指标、不加新告警：历史是排查用的读接口，不产生时间序列。

## 5. 验收

- 单测：`clamp`（null / 0 / 负数 / 超上限）、`application` 脏值 400、历史摘要不含 `reportJson`；
- 集成（Testcontainers MySQL + 真 HTTP）：同一服务发 3 份（1 过 2 红）→ `history` 倒序、`limit=2` 取两条、
  别的服务不混进来；未知服务 → 空数组 + `code=0`；`/release/last` 带 `reportJson` 且与上传原文一致；
- 演练：`./scripts/drill.sh release-report` 追加 5 条断言（history 2 条、limit=1 一条、未知服务空数组一条、摘要带发布单路径一条）；
- 手册第 11 节：排障顺序改成「先 `/release/last` 看这一份，再 `/release/history` 看是不是连续坏版本」。