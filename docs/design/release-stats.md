# 发布统计：这周发版顺不顺

## 1. 为什么做

发布这条链路已经能回答「最近一次过没过」（`/release/last`）、「连着几次红」（`/release/history`）。
复盘会上要的是另一种句子：**「这周 order-service 发了 6 次、红了 2 次、撤了 1 次」**。
拿 `history` 翻十页自己数，既慢又容易数漏，还没法跨服务比较。

这一件加 `GET /release/stats?application=&days=`：一条 `GROUP BY` 给出「发了几次 / 红了几次 / 撤了几次 /
成功率 / 最后一条什么性质」，服务之间按服务名排序，一眼看出谁最不稳。

## 2. 接口

**`GET /release/stats?days=7`**（可加 `&application=order-service`）

| 参数 | 取值 | 不传 / 越界 |
| --- | --- | --- |
| `application` | 服务名，规则同其它发布接口（`[A-Za-z0-9._-]+`，≤128） | 不传 = 所有服务 |
| `days` | 正整数，窗口天数，上限 30 | 不传或 `<=0` 用默认 **7**；超上限夹到 30 |

```json
{"code":"0","message":"ok","data":[
  {"application":"order-service","releases":3,"failed":1,"rollbacks":1,"reboots":1,
   "successRate":0.67,"lastFinishedAt":"2026-12-15T09:12:00Z","lastOk":true,"lastKind":"rollback"}
]}
```

```bash
# 这周每个服务发版顺不顺
curl -s "$BASE/release/stats?days=7" | python3 -m json.tool

# 只看一个服务最近 30 天
curl -s "$BASE/release/stats?application=order-service&days=30" | python3 -m json.tool
```

字段口径（写死，别靠猜）：

- `releases` 只数 `kind=release`；`rollbacks` 只数 `kind=rollback`——回滚不是「发布了一次」。
- `failed` 是 `kind=release AND smoke_ok=0` 的次数。
- `successRate = (releases - failed) / releases`，保留两位小数；**窗口内一次没发时是 0，不是 1**：
  「没发过」和「全都成功」在复盘里是两件完全不同的事。
- `reboots`：窗口内**相邻两次发布用的是同一个镜像**的次数（`A A A` → 2、`A B A` → 0、
  跨服务不串、`image_tag` 为空的那条把「相邻」打断）。它高说明「发版很勤但版本没动」，
  口径与取舍见 [同镜像重启计数](release-stats-reboots.md)。
- `lastOk`：最后一条是发布看冒烟结论，是回滚则恒为 `true`（回滚表示「已经撤了」，是好事）。
- 一条记录都没有时 `data` 是空数组 + `code=0`，不是 404。

## 3. 实现要点

- **三条语句，不在 SQL 里炫技**：`countByApplication` 用 `SUM(kind = ?)` 做条件计数、
  `GROUP BY application`；`findLatestInWindow` 按 `finished_at DESC, id DESC` 取窗口内明细，
  服务层 `putIfAbsent` 保留每个服务的第一条；`findImageRuns` 取窗口内每条发布的镜像，
  服务层顺序扫一遍数「相邻同镜像」（`reboots`，见 [同镜像重启计数](release-stats-reboots.md)）。
  合成一条要上窗口函数或相关子查询，读起来比多条语句贵。
- 两条语句都走 `idx_release_app_finished` / `idx_release_finished`：`finished_at >= ?` 是前缀条件，
  传了 `application` 时 `application = ?` 先过滤，分组只在窗口内的行上做。
- 时间窗在服务层换算成 `Instant`（`Instant.now().minus(Duration.ofDays(...))`），
  仓储只认「起点时刻」，与 `/release/history` 的 `sinceHours` 同一个路数。
- 不加新指标、不加缓存：数据量是「每次发布一行」，一个月几百行；加缓存反而会让人怀疑数字不准。

## 4. 不做

- 不写进 Prometheus 指标：`service` × 时间窗 × 成功率的组合只适合按需查，做成 Gauge 既会过期
  （窗口是滚动滑的）又会增加标签基数。
- 不做自动清理/物化表：`release_record` 只追加不清是既定选择（见 [发布记录](release-record.md)），
  统计按需聚合即可。
- 不给「平均恢复时长」「MTTR」：这些要的是一次事故的起止，发布记录里只有发布的结束时间，
  硬算会得出一个看起来精确其实没意义的数。
- 不加 `offset` 分页：结果行数等于「窗口内有发布的服务数」，几十行以内，排序后一次给全。

## 5. 验收

- 单测：次数与最后一条按服务合并、回滚当最后一条时 `lastOk=true`、成功率 3 次 1 败 = 0.67；
  没有明细时 `lastKind`/`lastFinishedAt` 为空；`days` 的 null/0/负数=7、超上限=30；非法 `application` 400。
- 集成测试（真实 MySQL）：1 天内两条发布（1 成 1 败）+ 一条回滚 → `releases=2`、`failed=1`、
  `rollbacks=1`、`successRate=0.5`、`lastKind=rollback`；9 天前那条在 `days=1` 下不计入；
  单服务过滤只回一行；无记录回空数组；非法服务名 400。
- 手册加一条 curl（`[runbook]` 的 curl 计数 20 → 21）。
