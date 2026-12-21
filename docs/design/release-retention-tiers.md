# 留存视图的按窗口分档：一次看全 30/90/180/365 天

## 1. 要解决的问题

`GET /release/retention?olderThanDays=90` 一次只回答**一个窗口**：这个窗口下总共多少行、超期多少、可删多少。而「该清了」之后的实际动作，几乎都是先**调窗口**：

- 清 90 天以前的，还是保守点只清 180 天以前的？
- 清完还剩多少？明年这个时候会不会又攒回来？
- 每个服务的最新一条（`pinned`）会占掉多少？

要回答这些，现在只能把 `olderThanDays` 改成 30 跑一次、改成 180 再跑一次，然后自己在终端里记两个数——每次都是一次全表 `COUNT`，而人记数字是会记错的（尤其`older` 与 `wouldDelete` 两列一起看的时候）。

发布收尾那句提示（[收尾提一句该清了](release-retention-prompt.md)）也只说「攒了 6000 行」，不说「窗口调成多少合适」。

## 2. 做什么

`GET /release/retention` 的响应多一个 `tiers` 数组，固定四档 `30 / 90 / 180 / 365` 天：

```json
"tiers": [
  {"days": 30,  "cutoff": "2026-11-21T03:11:07Z", "older": 4200, "wouldDelete": 4198, "pinned": 2},
  {"days": 90,  "cutoff": "2026-09-22T03:11:07Z", "older": 3600, "wouldDelete": 3598, "pinned": 2},
  {"days": 180, "cutoff": "2026-06-24T03:11:07Z", "older": 2100, "wouldDelete": 2097, "pinned": 3},
  {"days": 365, "cutoff": "2025-12-21T03:11:07Z", "older": 800,  "wouldDelete": 797,  "pinned": 3}
]
```

每档三个数，与主字段同名同义：

| 字段 | 含义 |
| --- | --- |
| `older` | `finished_at` 早于 `now - days` 的行数 |
| `pinned` | 该窗口下「最新一条也超期」的服务数（清理时这些行会被留下） |
| `wouldDelete` | `older - pinned`：真按这个窗口清，会少多少行 |

用法：把四档的 `wouldDelete` 横着看一遍，就知道「窗口开多大能一次处理掉多少」。想清掉大部分又不想碰近半年的，就选 180。

## 3. 关键决定

### `tiers` 与请求里的 `olderThanDays` 无关

`tiers` 是**调参参考表**，不论你传 `olderThanDays=45` 还是默认 90，四档都在。加 `?tiers=30,60` 这种参数会让 URL、校验、文档三处都变复杂，而实际拍板就在这几个量级上；真要算别的窗口，主字段本身就能任意传（30..3650）。

### 固定四档，不跟着 `olderThanDays` 走

如果 `tiers` 是「以请求窗口为中心展开」，同一次调参要请求好几次才能换中心；固定档位才能横着比。

### 单次 SQL 条件聚合，不是循环查四遍

四档用一条 SQL 的 `SUM(finished_at < ?)` × 4 算完（一次扫表）。循环调四遍 `summarize` 有三个问题：扫四遍表；四次之间 `Instant.now()` 有毫秒差，跨档数字可能不单调；代码里会出现四份一样的聚合逻辑。

### 报 `wouldDelete` 而不只报 `older`

运维真正想知道的是「清完剩多少」。`older` 会被 `pinned` 高估——每个服务至少有一条要留，服务多的时候（20 个服务 × 1 条 = 20）差别不大，但 `older` 本身也不等于「可删」，两个数并排摆出来最省解释。

## 4. 口径细节

- **同一时刻算四档**：`now` 取一次，四个 `cutoff` 由它减出来，保证四档之间严格可比。
- **`older` 单调不增**：`days` 越大，`cutoff` 越早，超期行数越少。这条不是代码保证的，是数据保证的；自检里用真实数据钉住一次。
- **`application` 过滤同样生效**：`?application=order-service` 时四档只算这个服务，`pinned` 也就 0 或 1。
- **空表**：四档全是 `0/0/0`，`cutoff` 照给（不是 `null`）——运维看到 `cutoff` 就知道这个数是按哪个时刻算的。
- **不做「档位之间的差值」**：`older(30) - older(90)` 是「30~90 天那段有多少行」，看起来有用，但它是两个数的减法，拿 `tiers` 自己就能算，不必在响应里再存一份会互相打架的数。

## 5. 与既有能力的关系

- 主字段 `olderThanDays / cutoff / total / older / wouldDelete / pinned` 一个都没动，老调用方不受影响，只是多了一个键；
- `POST /release/retention/cleanup` 完全不变——预演与真删仍然按 `olderThanDays` 走，`tiers` 只负责帮人挑这个参数；
- 发布收尾那句提示（`warn_retention_pressure`）不变：它只在阈值到了才说一句，看细节仍然是人打开 `/release/retention`。

## 6. 验证

- **单测**（`ReleaseRetentionServiceTest`，+4）：四档分别求和并扣 `pinned`；空表四档全 0；请求窗口传 45 时 `tiers` 仍是 30/90/180/365（`olderThanDays` 保持 45）；`application` 过滤透传到仓储。
- **集成测试**（`ReleaseReportIntegrationTest`，+1 个方法 + `retentionAndCleanup` 里 2 条断言）：真实 MySQL 里造 400/200/40 天前 + 1 小时前四条记录 → 四档 `older` 依次 3/3/2/1、`wouldDelete` 相同；`legacy-service` 只有 100 天前的数据时，30 与 90 档 `pinned=1`。
- **文档**：`docs/runbook.md` 的留存段补一段读数解释；`docs/design/README.md` 索引挂链。
- **有效性实测**：把 `wouldDelete` 改成直接用 `older`（不扣 `pinned`）→ 单测与 IT 的 `pinned` 断言红；把四档里的 180 写错成 18 → 档位与数值断言红；把 `SUM(finished_at < ?)` 的 `<` 改成 `>` → 全部数值反了，红。
