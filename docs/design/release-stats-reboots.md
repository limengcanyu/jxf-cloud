# 统计里的「同镜像重启」：把「假装在发版」变成一个数

`/release/stats` 现在回答「发了几次 / 红了几次 / 撤了几次」。但它数不出另一种情况：

> 一周发了 12 次，每次全绿——可这 12 次用的都是**同一个镜像**。

这就是[版本对比](release-version-diff.md)在单次发布里会提示的「同一镜像重启」，单次只是提示；
放到一周的窗口里，它就变成一个可以排序、可以比对的指标。它的含义很具体：
**发版频率很高、镜像没动**，多半是流水线把「重启」当成了「发布」，或者 tag 被固定成了 `latest`。

## 1. 定义

`reboots` = 窗口内**同一服务、相邻两条发布记录用的是同一个 image** 的次数。

按 `finished_at, id` 正序排成一条序列，逐对比较：

| 序列（image） | reboots | 说明 |
| --- | --- | --- |
| `A A A` | 2 | 两次「重启式发布」 |
| `A B A` | 0 | 中间真换了版本，不算 |
| `A A B B` | 2 | 两段各一次 |
| `A` | 0 | 只有一条谈不上「相邻」 |

三个边界：

- **只数发布（`kind=release`）**：回滚的 image 是「撤回去的版本」，和「把同一版再发一次」不是一回事。
- **`image_tag` 为空的记录跳过**，不参与相邻比较：两条都没记镜像，不代表它们是同一个镜像
  （加列之前的老数据都是 NULL）。
- **跨服务不比较**：序列先按 `application` 分组，`order` 的最后一条与 `point` 的第一条无关。

## 2. 为什么不放进 Prometheus

`reboots` 是「一个窗口内的相对量」，每次查询窗口不同结果就不同，做成 Gauge 会被
「最后一次查询的窗口」污染——面板上的数字取决于谁最后点了接口，这是最坏的一种指标。
它属于**复盘读数**，和 `successRate` 一样留在接口里。

## 3. 实现

- `ReleaseStatsItem` 加一个 `reboots`（放在 `rollbacks` 之后，与另外三个计数挨着）；
- 仓储多一条明细查询：`SELECT application, image_tag FROM release_record
  WHERE kind='release' AND image_tag IS NOT NULL [AND finished_at >= ?] [AND application = ?]
  ORDER BY application, finished_at, id`，窗口与另两条一致；
- 服务里顺序扫一遍、相邻比较即得，不做 `GROUP BY`：SQL 数「相邻重复」要么用窗口函数，
  要么自连接，都比三十行 Java 难读，而记录量是「每次发布一行」。

## 4. 验收

- 单测：`A A A` → 2；`A B A` → 0；跨服务不串；`image_tag` 为空的行跳过；
  没有明细行时 `reboots=0`（不是 null）。
- 集成测试（真 MySQL + 真 HTTP）：同一服务发三次（`1.4.0`、`1.4.0`、`1.5.0`）+ 另一个服务一次，
  `/release/stats?application=order-service&days=7` 的 `reboots` 为 1，全量查询里两个服务各是 1 与 0。
- 文档：`docs/runbook.md` 第 9 节的 stats 字段说明、`docs/design/release-stats.md` 的字段表、
  `README.md` 的一句、`TESTING.md` 的用例说明跟着加。