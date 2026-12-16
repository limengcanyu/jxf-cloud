# 发布版本台账：每个 tag 发过几次、过没过

`/release/history?image=` 能回答「这个 tag 发过几次」，但要一次一次数；
`/release/stats` 给的是「服务级别」的汇总，看不出「哪个 tag 一直在发」。

复盘时的问题却是版本级别的：

> 服务这一周发了 6 次，是 3 个版本各发两次，还是同一个版本折腾了 6 次？

这一件加一个按镜像聚合的只读视图。

## 1. 接口

**`GET /release/versions?application=&days=`**

| 参数 | 取值 | 不传 / 越界 |
| --- | --- | --- |
| `application` | 服务名，规则同其它发布接口（`[A-Za-z0-9._-]+`，≤128） | 不传 = 所有服务混排（每行带 `application`） |
| `days` | 正整数，窗口天数，上限 30 | 不传或 `<=0` 用默认 **7**；超上限夹到 30 |

```json
{"code":"0","message":"ok","data":[
  {"application":"order-service","imageTag":"registry/athena/order:1.4.0","releases":3,"failed":1,
   "firstFinishedAt":"2026-12-11T02:00:00Z","lastFinishedAt":"2026-12-14T09:30:00Z",
   "lastOk":false,"lastRevision":"43"}
]}
```

- `releases` / `failed`：这个 tag 在窗口内发过几次、其中几次冒烟没过；
- `firstFinishedAt` / `lastFinishedAt`：首次与末次发布的时间——「一个 tag 活了多久」；
- `lastOk` / `lastRevision`：这个 tag **最近一次**发布的结论与 revision
  （revision 直接可以拿去喂 `--rolled-back-to`）；
- 排序：`lastFinishedAt` 倒序（最近还在发的 tag 排前面）。

## 2. 口径

- **只数发布**（`kind=release`），回滚不进来：回滚的 `image_tag` 是「撤回去之后跑的镜像」，
  把它混进版本台账会得出「这个 tag 发了 1 次」这种错觉。
- **`image_tag` 为空的老记录不进入台账**：没有镜像就归不了版本。它们仍在 `/release/history` 里，
  只是这里看不到——比塞一行 `imageTag: null` 把所有未知记录糊在一起更诚实。
- **按 `(application, imageTag)` 分组**：不同服务出现同名 tag 是常事（比如都用 `latest`），
  混在一起数没有意义。指定了 `application` 时每行仍带该字段，前端不必分情况处理。
- **不提供「这个 tag 被回滚过几次」**：回滚记录里没有「撤掉的是哪个 tag」这一列
  （`rolledBackTo` 是 revision 号，存在 `report_json` 里），硬推断只能得出「看起来像」的结论。
  要判断这点，用 `/release/history?application=&kind=rollback` 对着时间线看。

## 3. 实现

- 仓储一条明细查询：`SELECT application, image_tag, revision, smoke_ok, finished_at
  FROM release_record WHERE kind='release' AND image_tag IS NOT NULL [AND finished_at >= ?]
  [AND application = ?] ORDER BY application, finished_at, id`；
- 服务层用 `LinkedHashMap` 按 `(application, imageTag)` 聚合，再按 `lastFinishedAt` 倒序排序——
  几十行数据，不值得为它写 `GROUP BY` + `ORDER BY MAX(finished_at)` 的 SQL；
- 新增 `ReleaseVersionItem` 与 `ReleaseVersionRun` 两个 record。

## 4. 验收

- 单测：同一 tag 发两次（1 成 1 败）→ `releases=2`、`failed=1`、`lastOk=false`、首次/末次时间正确；
  两个服务用同一个 tag 名 → 分成两行；`image_tag` 为空的行被跳过；`days` 的 null/0/负数按 7、
  超上限夹到 30；非法 `application` 400。
- 集成测试（真 MySQL + 真 HTTP）：order 发 `1.4.0` 两次（一成一败）、`1.5.0` 一次，
  point 发一次——`/release/versions?days=7` 返回三行且按时间倒序；`?application=order-service`
  只剩两行；`?days=1` 里 9 天前的记录不计入。
- 文档：`docs/runbook.md` 第 9 节、`README.md` 的一句、`TESTING.md` 的用例说明。