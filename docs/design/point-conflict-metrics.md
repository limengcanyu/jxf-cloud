# 冲突明细的写入侧指标：让「钥匙被复用」在监控上可见

> 状态：设计（未开发）。业务侧第九件，`athena-point-service`。

## 1. 问题

到现在为止，「同一把钥匙被用来记另一笔账」这件事只有三个落点：

- 一张表 `point_idempotency_conflict`（明细，要人去看）；
- 每条一行 `WARN` 日志；
- `athena.point.deduct{result=reused}` / `athena.point.adjust{result=reused}` /
  `athena.point.credit{result=reused}` 三个已有计数——但它们混在各自业务路径的指标里，
  和「扣减成功几次」共用一个指标名，只按 `result` 标签区分。

结果是：想知道「今天一共发生了多少次键复用、哪条路径最多」，得写三个查询再自己加；
而归档暴露的 `athena.point.conflict.rows` 是**表有多大**（含全部历史与保留窗口），不是**发生了多少**。

## 2. 口径

| 指标 | 类型 | 标签 | 含义 |
| --- | --- | --- | --- |
| `athena.point.conflict` | Counter | `kind=deduct\|adjust\|credit` | 明细**成功写入**的条数，等于冲突发生次数 |
| `athena.point.conflict.failed` | Counter | 无 | 明细写入失败次数（表缺失、库不可用） |

几个决定：

- **标签值用小写**（`deduct`/`adjust`/`credit`），与 `result=deleted|failed`、`result=applied|duplicate|reused`
  这些既有标签风格一致；表里的 `kind` 仍是大写闭集，两者不互相改写。
- **只在写入成功后 +1**：指标回答的是「发生过多少次冲突」，不是「尝试过多少次」。写失败单独计
  `athena.point.conflict.failed`——那条路径上明细丢了，运维必须知道证据本身不可靠。
- **不加 `biz_key` 标签**：幂等键的基数等于业务笔数，加到标签上会炸出高基数，直接拖垮 Prometheus。
  要按钥匙查，走 `GET /point/idempotency-conflict?bizKey=`。
- **不与 `athena.point.deduct{result=reused}` 合并**：那三个是「业务路径的结果分布」，
  这个是「冲突事件的统一入口」，告警和看板按用途各取所需，合并会让两边都别扭。

## 3. 为什么值得单独一件

三个 `result=reused` 指标回答不了两个问题：

1. **总量**：`sum(rate(athena.point.deduct{result="reused"}[1h])) + ...` 写起来就知道没人会天天写；
2. **写失败**：目前明细写失败只有 `WARN`，指标上完全看不见——历史上踩过「表没建、冲突全丢」的场景，
   那段时间三个 `reused` 照常在涨，看起来一切正常。

加一个 `athena.point.conflict{kind}` 与一个失败计数，这两件事各一行查询就能回答。

## 4. 落点

- 新增 `conflict/PointConflictMetrics`：持有 `MeterRegistry`，按 `kind` 缓存 Counter（`ConcurrentHashMap`），
  暴露 `recorded(kind)` 与 `failed()`；
- `PointIdempotencyConflictRecorder` 构造器多一个 `PointConflictMetrics`：写入成功后 `recorded(kind)`，
  `catch` 里 `failed()`；
- 装配点不用改：`Recorder` 是 `@Component`，指标类也是 `@Component`，构造注入即可；
  四个直接 `new` 它的测试文件补参数。

## 5. 不做

- 不加告警规则：与前面几件同一口径（告警 37 条已定），要看趋势用查询；
- 不做按 `biz_key` 的标签；
- 不改已有的三个 `result=reused` 指标（它们仍回答「这条路径的结果分布」）；
- 不动表结构与查询口。

## 6. 验证计划

1. `PointIdempotencyConflictMetricsTest`：同 `kind` 两次写入计数器为 2；不同 `kind` 互不影响；
   失败计数只数失败；同一 `kind` 的 Counter 实例被复用（不重复注册）。
2. `PointIdempotencyConflictTest`（真库）加两条：409 之后 `athena.point.conflict{kind=deduct}` 为 1；
   把明细表删掉再触发一次冲突 → `athena.point.conflict.failed` 为 1、业务仍按 409 返回、不抛 500。

## 7. 已开发并测过

改动面（三处）：

- 新增 `athena-point-service` 的 `conflict/PointConflictMetrics`：构造注入 `MeterRegistry`，
  `recorded(kind)` 按 `kind` 缓存 Counter（`ConcurrentHashMap`，标签值 `toLowerCase()`），
  `failed()` 走构造期注册好的 `athena.point.conflict.failed`；`recordedCount(kind)` / `failedCount()`
  给测试用，包内可见。
- `PointIdempotencyConflictRecorder` 构造器加第三个参数；`executeWithoutResult` 之后 `recorded(kind)`，
  `catch` 里先 `failed()` 再打 `WARN`。
- 装配不用改（两个都是 `@Component`，构造注入），但五处直接 `new` 的测试要补参数：
  `PointAdjustQueryTest`（mock 仓库）、`PointAdjustServiceTest`、`PointDeductServiceTest`、
  `PointDeductLotTest`、`PointIdempotencyConflictTest`（这条把 `PointConflictMetrics` 提成字段，好在用例里读）。

测试（point-service 152 → 158）：

| 用例 | 钉住什么 |
| --- | --- |
| `PointIdempotencyConflictMetricsTest`（4） | 同 `kind` 两次 = 2 且注册的标签是小写 `deduct`；`DEDUCT`/`ADJUST`/`CREDIT` 各数各的，没出现过的 `kind` 是 0 不是 null；同一 `kind` 只注册一个 Counter；`failed()` 只动失败计数 |
| `PointIdempotencyConflictTest#countsConflictMetric` | 真库 409 之后 `recordedCount("DEDUCT")` 为 1、`ADJUST` 仍为 0（不串路径）、失败为 0 |
| `PointIdempotencyConflictTest#countsFailedMetricWhenDetailCannotBeWritten` | `DROP TABLE point_idempotency_conflict` 再撞一次：`failedCount` 为 1、成功计数仍 0、业务照样 409（不是 500），`finally` 里重建表以免污染后续用例 |

两条变异都被抓住：① 拿掉 `metrics.recorded(kind)` → `countsConflictMetric` 红（期望 1 实得 0）；
② 标签不做 `toLowerCase()` → 指标单测两条红（按小写标签取不到 Counter，`NoSuchElementException`）。
还原后模块 158 条全绿。

一个测试写法上的坑：验证「写失败也要计数」必须真的让库拒绝写入。第一版想用 mock 仓库抛异常，
但 `Recorder` 的 `transactionTemplate` 是 `REQUIRES_NEW`，mock 不参与事务，抛异常确实会走到 `catch`——
不过这样只测了 `catch` 分支，测不到「真库里表没了」这条现实路径。最后选 `DROP TABLE` + `finally` 重建，
代价是这条用例不能和别的用例并行跑（同一个库）。
