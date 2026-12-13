# 积分过期任务心跳：轮数、耗时与整轮失败

## 1. 问题

过期任务（`PointExpireScheduler` + `PointExpirer`）此前只有两个 Counter：`athena.point.expire.expired`
（过期掉的积分）和 `athena.point.expire.failed`（单批失败次数）。`expireSafely()` 把异常吞进日志，
**任务停了和任务在跑但没到期批次，指标上一模一样**——都是「expired 不涨、failed 为 0」。

这和 outbox 巡检当初的缺口是同一个：`expired`/`failed` 都是事件计数器，没人触发就没有新样本，
看板上天然安静。区别在于过期任务默认 **1 小时才跑一轮**，静默期更长，出问题时更难发现。

## 2. 指标设计

新增 `PointExpireMetrics`，三个指标：

| 指标 | 类型 | 含义 | 用途 |
| --- | --- | --- | --- |
| `athena.point.expire.runs` | Counter | 累计跑完的轮数（成功失败都算） | 唯一能回答「任务还活着吗」的单调计数器 |
| `athena.point.expire.duration` | Gauge（秒） | 最近一轮墙钟耗时 | 单轮变慢会把 `scheduleWithFixedDelay` 拖成不间断扫表 |
| `athena.point.expire.round.failures` | Counter | 整轮抛异常的次数 | 数据库不可用/表缺失这类「一个批次都没处理」的失败 |

三处刻意的取舍：

1. **轮数在 `finally` 里记。** 只在成功分支记的话，「停摆」与「每轮都报错」在看板上长得一样；
   失败另有 `round.failures` 表达，`runs` 只负责「跑了」。
2. **整轮失败与单批失败分开。** `PointExpirer.FAILED_METRIC` 记的是余额不足这类业务失败，
   属于对账范围（不该半夜叫人）；`round.failures` 只记异常冒到调度器的情况，那才是任务坏了。
3. **`MeterRegistry` 可空，降级为不记录。** 与 `OutboxPatrolMetrics` 一致，单元测试与
   无 actuator 的场景不需要伪造注册表。

## 3. 告警

`deploy/monitoring/prometheus/rules/athena-point-expiry.yml`：

```promql
# 停摆：默认 interval 1h，两小时窗口正常应有 2 轮
sum(increase(athena_point_expire_runs_total[2h])) == 0        # for: 30m
# 整轮失败
sum(increase(athena_point_expire_round_failures_total[1h])) > 0   # for: 10m
# 单轮耗时超过 interval 的一半
max(athena_point_expire_duration_seconds) > 1800              # for: 10m
```

**窗口与 interval 耦合**：`[2h]` 是按默认 1h 取的「两轮」。把 `athena.point.expiry.interval`
调到 1h 以上必须同步放宽窗口，否则健康任务也会被判停摆——这一点写在规则注释里，没有在代码里
强制校验（interval 本身是合法配置，只是告警窗口要跟着改）。

`for: 30m` 的作用：容忍一次滚动发布（新副本首轮要等一个 interval）和一次数据库抖动，
连续两小时没有一轮跑完才叫人。

表达式都用 `sum` 聚合：多副本各自跑过期任务时，一个副本的计数器冻住、另一个在涨，仍算任务活着，
不能按实例逐条判断（会误报）。

## 4. 看板

`athena-rejections.json` 追加行「积分过期」（row id 20，面板 21–23），与「outbox 巡检」行并列：

| 面板 | 查询 | 读数含义 |
| --- | --- | --- |
| 最近一轮过期耗时 | `max(athena_point_expire_duration_seconds)` | >1800s 橙、>3600s 红 |
| 近 2 小时过期轮数 | `sum(increase(athena_point_expire_runs_total[2h]))` | 0 变红，正常 ≥2 |
| 过期速率与整轮失败 | `rate(expired[5m])` + `rate(round_failures[5m])*60` | 业务量与故障同屏对照 |

放拒绝看板而不是运行时看板：它和「outbox 巡检」一样是后台任务的健康度，和业务失败放在一起
更容易对照看——过期停了，余额与批次合计会开始漂移，紧接着就是对账告警。

## 5. 测试

- 单测（`PointExpireSchedulerTest`，+2 例）：
  - `recordsHeartbeatEveryRound`：正常一轮 → `runs=1`、`round.failures=0`、耗时被记录；
    把 `point_lot` 改名制造整轮异常 → `runs=2`（失败也计数）、`round.failures=1`。
  - `runsWithoutMeterRegistry`：传 `null` 指标对象仍能正常过期，不抛异常。
- 规则单测（`deploy/monitoring/prometheus/tests/point-expiry-stalled.test.yml`，6 组）：
  轮数增长不报 / 停涨 90 分钟报 / 一个副本冻住另一个在跑不报 / 整轮失败报 /
  只有 `failed`（业务失败）增长不报 / 单轮 2400s 报慢。

## 6. 验收

- `mvn -pl :athena-point-service test -Dtest=PointExpireSchedulerTest`：8 例全绿。
- `promtool check config` + `promtool test rules tests/point-expiry-stalled.test.yml`：SUCCESS。
- 全量 `./scripts/verify.sh`：point-service 110 → 112，全量 478 → 480。
