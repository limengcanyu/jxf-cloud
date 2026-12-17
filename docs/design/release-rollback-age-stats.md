# 回滚统计：那版活了多久

`/release/stats` 现在只给「窗口内回滚了几次」。次数说明不了性质：

- 发出去**十分钟**就被撤 → 大概率是冒烟过了但线上不对，属于「发布流程漏了检查」；
- 跑**两周**才撤 → 属于「跑久了才发现的问题」，跟发布质量关系不大。

同一个 `rollbacks=2`，两种情况的处置完全不一样。而「撤掉的那版活了多久」这件事，
数据其实已经在库里：每张回滚单的 `finished_at`，加上它撤掉的那条发布的 `finished_at`。

## 1. 规则

`ReleaseStatsItem` 增加三个字段（每个服务一行）：

| 字段 | 含义 |
| --- | --- |
| `rollbackSamples` | 参与计算的回滚次数：窗口内、且能找到「它撤的那一版」的回滚 |
| `avgRollbackAfterMinutes` | 平均存活分钟数，保留一位小数；没有样本时 `null` |
| `maxRollbackAfterMinutes` | 最久的一次存活分钟数，保留一位小数；没有样本时 `null` |

- 「存活」= 被撤那版发布的 `finished_at` → 这张回滚单的 `finished_at`。回滚单的 `started_at` 是 `NULL`
  （回滚不跑冒烟），只有结束时间可用；因此这个数**含回滚自身耗时**（`rollout undo` + 等就绪，通常几十秒），
  文档里要写清楚，别当成纯「发了多久就出事」。
- 找不到「被撤的那版」（库刚建、或那张回滚单之前这个服务一版都没发过）的回滚不计入样本，
  但**仍计入** `rollbacks`——「回滚了几次」与「回滚撤的是活多久的版本」是两件事。
- 间隔为负（报告体被补传、`finished_at` 早于那次发布）的样本跳过，不让一个坏时间把平均值带偏。
- 没有样本时 `avg`/`max` 是 `null` 而不是 0：`0` 会被读成「一发布就被撤」，那是完全相反的意思。

## 2. 为什么在 SQL 里就把「它撤的是哪一版」配出来

窗口是 `days` 天，但**被撤的那版可能在窗口之前**（跑了 30 天才撤，窗口却是 7 天）。
如果在服务里只扫窗口内明细找「前一条发布」，这种最值得关注的样本会被漏掉。

所以仓储直接用一条带相关子查询的语句配好每张回滚单的「前一版」：

```sql
SELECT r.application, r.finished_at AS rolled_back_at, p.finished_at AS released_at
FROM release_record r
LEFT JOIN release_record p
  ON p.id = (SELECT MAX(x.id) FROM release_record x
             WHERE x.application = r.application AND x.kind = 'release' AND x.id < r.id)
WHERE r.kind = 'rollback' AND r.finished_at >= ?
```

`LEFT JOIN` 保证配不上时 `released_at` 为 `NULL`（那一条只进 `rollbacks`、不进样本），
条件仍是「同服务、id 更小的最近一条发布」，与详情里的 `rolledBackFrom` 同一口径。
窗口过滤只作用在**回滚单**上，配出来的发布不受窗口限制——这正是想要的效果。

## 3. 实现要点

- 新类型 `ReleaseRollbackRun(String application, Instant rolledBackAt, Instant releasedAt)`；
  仓储 `findRollbackRuns(application, since)`。
- 服务里 `countRollbackGaps(runs)` 静态方法（与 `countReboots` 并列）：按服务累加样本数、总和、最大值，
  空 `releasedAt` 与负间隔跳过；分钟数四舍五入到一位小数。
- `ReleaseStatsItem` 在 `reboots` 之后插入这三个字段；`stats(...)` 组装时按服务取。

## 4. 验收清单

1. `ReleaseReportServiceTest`：`countRollbackGaps` 覆盖 —— 两条回滚取平均且 `max` 是较大的那条；
   跨服务不串；`releasedAt` 为空跳过但不算 0；负间隔跳过；一条样本都没有时 `samples=0`、`avg`/`max` 都是 `null`；
   `stats` 返回的行带上这三个字段。
2. `ReleaseReportIntegrationTest`：真库真 HTTP —— 发一版再回滚，`/release/stats` 的 `rollbackSamples=1`
   且 `avgRollbackAfterMinutes == maxRollbackAfterMinutes > 0`；再造一张「配不上前一版」的回滚单（另一个服务），
   它的 `rollbacks=1` 而 `rollbackSamples=0`、`avg` 为 `null`。
3. `verify.sh --no-k8s` 全绿；`[docs]` 数字对账不变。
4. 文档同步：`docs/design/README.md` 索引、`docs/runbook.md` 第 9 节、`README.md`、`TESTING.md`。
