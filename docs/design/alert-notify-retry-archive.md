# 死信清理：发不出去的通知也得有个了结

> 状态：已开发并测过（第 10 节）。`athena-alert-service` 第十三件，接在[通知重投](alert-notify-retry.md)之后。

## 1. 问题

重投队列只删「发成功」的行。转成 `DEAD` 的行留在表里没人管：一是不再有人看它，
二是它和「此刻还在重投的」混在同一张表，`pending` 一眼看得出、`dead` 只会越来越大。

上一件把「不做死信自动过期清理」写进了不做清单，理由是「量小，先让人看见」。
一旦对端挂了半天，DEAD 就会攒出成千行；那时候 `/alert/notify/retries?status=dead` 只会返回最近 50 条，
更早的死信既查不到、也不会消失——既不是「留着有用」，也不是「已经清掉」。

这一件给它一个明确的寿命：**DEAD 留 30 天，到期分批删**。

## 2. 只清 DEAD，不碰 PENDING

| 状态 | 处理 |
| --- | --- |
| `PENDING` | **永不清理**。它还没发出去，删掉等于把这条通知彻底丢了 |
| `DEAD` 且 `updated_at < now - retention` | 分批删 |
| `DEAD` 且未到期 | 留 |

「到期」看 `updated_at` 而不是 `created_at`：`replay` 会把 `attempts` 清零、`updated_at` 刷新，
一条被人工救过又再次失败的死信，应该从最后一次尝试重新算寿命。

## 3. 分批删，不是一条 DELETE 删到底

与冲突明细归档同一个理由：不带 `LIMIT` 的删除会锁住大范围行，长事务把从库延迟和 binlog 一起推高。

```sql
DELETE FROM alert_notify_retry
WHERE status = 'DEAD' AND updated_at < ?
ORDER BY id LIMIT <batch-size>
```

每批从最老的开始（`id` 自增，与时间同向），删不满一批就说明窗口外已经清完，提前结束。

## 4. 删之前留一句日志

死信是「这条通知彻底没送达」的唯一凭证，删掉之前要能回答「删了什么」：

```
WARN 死信清理：删除 37 条（早于 2026-11-23T00:00:00Z 的最后一次尝试），
     最早 id=1203、最晚 id=5190，最长重试 5 次
```

一条汇总，不是逐条。逐条打在量大的时候只会把日志冲垮，而 `fingerprint` 在重投失败那条
`WARN` 里已经出现过一次。

## 5. 调度与端点

- `AlertNotifyRetryArchiveScheduler implements SmartLifecycle`，单线程 `scheduleWithFixedDelay`，
  默认 `interval=1h`——清理一小时一次足够，与重投的 15 秒不在一个量级，所以是**另一个**定时器，
  不复用重投那轮；
- 与重投那轮各用各的锁（清理不动 `PENDING`，与发送没有互斥关系）；
- 单轮异常只记 `ERROR` 与计 `failed`，`nextRunAt` 照常往后排；
- `POST /alert/notify/retries/purge` 手动跑一轮，返回 `{deleted, cutoff, batches, durationMillis}`；
- `GET /alert/notify/retries/summary` 补三个字段：`retentionDays`、`lastPurged`、`nextPurgeAt`。

## 6. 配置

```yaml
athena:
  alert:
    notify:
      retry:
        archive:
          enabled: true
          retention: 30d      # 下限 7d
          interval: 1h
          batch-size: 200
          max-batches: 10     # 一轮最多 2000 行
```

构造期校验：`retention >= 7d`、`interval > 0`、`batch-size >= 1`、`max-batches >= 1`。
`retention` 短于一周直接失败——那多半是配错了，而不是真想只留三天。

## 7. 指标

- `athena.alert.notify.retry.purged`（counter，按本轮删除条数累加）
- `athena.alert.notify.retry.archive.failed`（counter，整轮失败）

不加 `dead` 的 gauge：上一件定过「死信需要人看，不该被一条曲线糊过去」，`summary` 里的 `dead`
与列表才是它的正确读口。

## 8. 不做

- 不清理 `PENDING`；
- 不自动 replay 死信（什么时候值得再发一次，是人的判断）；
- 不做「删前导出到冷表」：payload 留 30 天足够复盘，长期堆着只会让「现在还有没有发不出去的」更难看清；
- 不做分页删除的断点续跑（一轮删不完下一轮接着删，`id` 排序天然保证不会漏）。

## 9. 验证计划

真库（`AlertNotifyRetryArchiverIntegrationTest`，Testcontainers MySQL）：

| 用例 | 钉住什么 |
| --- | --- |
| 超期 `DEAD` 被删 | 基本路径，返回删除数 |
| 未超期 `DEAD` 留着 | 边界按 `updated_at` 判，不是 `created_at` |
| `PENDING` 再老也不删 | **最关键的一条**：删掉等于丢通知 |
| 超过 `max-batches * batch-size` 的行一轮只删这么多 | 分批上限生效 |
| 被 `replay` 过又死掉的行按新的 `updated_at` 算 | 寿命从最后一次尝试起算 |

单测（`AlertNotifyRetryArchiveSchedulerTest`）：`enabled=false` 一轮不做；撞锁跳过；
整轮抛异常不打死且 `nextRunAt` 往后排。

变异（都要被抓）：

1. 删条件去掉 `status = 'DEAD'` → 「`PENDING` 再老也不删」红；
2. 时间比较 `<` 改 `>` → 「超期被删」红；
3. 分批上限不生效（去掉 `LIMIT`）→ 「一轮只删这么多」红。

## 10. 已开发记录

**改动面**：新增 `AlertNotifyRetryArchiver`（`DELETE … WHERE status='DEAD' AND updated_at < ? ORDER BY id LIMIT n`，
删不满一批提前结束，删前一条汇总 `WARN`）、`AlertNotifyRetryArchiveScheduler`（`SmartLifecycle` + 单线程
`athena-alert-notify-archive`，`runOnce` 返回 `RunResult{skipped,success,deleted,cutoff,durationMillis}`）；
`AlertNotifyProperties.Retry.Archive`（enabled/retention=30d/interval=1h/batch-size=200/max-batches=10）；
`AlertReceiptMetrics` 加 `retryPurged(int)` 与 `retryArchiveFailed()`；`AlertNotifyConfiguration` 手工装配两个 bean
（`Archive` 同样是内部类，不是独立 bean）；控制器加 `POST /alert/notify/retries/purge`，summary 补
`retentionDays`/`lastPurged`/`nextPurgeAt`；`application.yml` 补 `retry.archive` 段。

**测试**：alert-service 240 → **250**（单测 161→165、IT 79→85）。
- 真库 6 例（`AlertNotifyRetryArchiverIntegrationTest`）：超期 `DEAD` 删并返回条数、未到窗口的留着、
  `PENDING` 拿「现在」当截止也不删、一轮只删 `max-batches*batch-size`（2*3 删 6 留 4，下一轮删完）、
  `created_at` 很旧但 `updated_at` 是两天前的死信不删、`retention<7d` 与批量参数非正构造期抛。
- 单测 4 例（`AlertNotifyRetryArchiveSchedulerTest`）：关掉一轮不碰库、撞锁跳过（另起线程占锁，
  `ReentrantLock` 可重入）、整轮抛异常不打死且 `nextRunAt` 往后排并计 `archive.failed`、成功时 `lastPurged` 与
  `nextRunAt` 都对。

**变异**（三条都被抓住，跑完即恢复）：去掉 `status='DEAD'` → 「`PENDING` 再老也不删」红；`<` 改 `>` →
超期删与批次上限多条红（5 条）；去掉 `LIMIT` → 批次上限红。
