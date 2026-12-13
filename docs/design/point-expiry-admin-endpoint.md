# 积分过期任务管理端点：读数与手动触发一轮

## 1. 为什么做

上一件给过期任务补了心跳指标（`runs`/`duration`/`round.failures`）和三条告警，但运维拿到告警后
只能看日志，或者改配置重启去验证「任务到底能不能跑」。`/actuator/outbox` 已经证明了这套
「读数 + 手动触发」的入口有多省事：不用等一个 interval，也不用碰数据库。

这一件把同样的入口给过期任务：`/actuator/point-expiry`。

## 2. 端点设计

| 项 | 取值 |
| --- | --- |
| 端点 id | `point-expiry`（`/actuator/point-expiry`） |
| 装配开关 | `athena.point.expiry.admin.enabled=true`，默认 `false`（与 outbox 的 `admin.enabled` 同口径） |
| 暴露 | 还需把 `point-expiry` 加进 `management.endpoints.web.exposure.include`，两把锁都开才有路径 |
| 读操作 | `GET /actuator/point-expiry` |
| 写操作 | `POST /actuator/point-expiry`，无参数，同步跑一轮 |

读操作返回的是**快照**，不是实时聚合：

```json
{
  "running": true,
  "interval": "PT1H",
  "batchSize": 200,
  "runs": 12,
  "roundFailures": 0,
  "lastRunMillis": 34,
  "lastExpiredBatches": 3,
  "nextRunAt": "2026-12-13T12:00:00Z",
  "inFlight": false
}
```

- `running` 是 `SmartLifecycle` 状态（定时器是否已启动），`inFlight` 是「当前是否有一轮正在跑」。
  两者分开：任务启动着、但一轮正在扫表，这时触发应该被拒绝而不是排队。
- `runs`/`roundFailures`/`lastRunMillis` 直接读 `PointExpireMetrics` 的计数器，和 Prometheus 同源，
  不会出现「端点说跑了 12 轮、指标说 11 轮」。
- `nextRunAt` 在每轮结束（成功或失败）时置为 `结束时间 + interval`；一次都没跑过时为 `null`。
  `scheduleWithFixedDelay` 的语义就是「跑完再等一个 interval」，这样算与调度器一致。

写操作返回：

```json
{ "skipped": false, "success": true, "expiredBatches": 3, "durationMillis": 34 }
```

- `skipped=true`：已有一轮在跑，本次没有执行（`tryLock` 失败即返回，不排队）。
  入参没有「等待」选项——运维要的是「现在能不能跑」，排队执行会让人误以为点了没反应。
- `success=false`：这一轮抛了异常（数据库不可用、表缺失），已按正常失败计数并写日志，
  端点本身不返 5xx：查询任务状态不该因为任务坏了而变成 500。

## 3. 并发与一致性

调度线程（`athena-point-expirer` 单线程）和 HTTP 线程会同时调 `runOnce()`，用一个
`ReentrantLock.tryLock` 串行化：

- 定时轮正在跑时点触发 → `skipped=true`，不改任何计数；
- 触发轮正在跑时定时器到点 → 定时器这一轮 `skipped`，等触发轮结束后的下一个 interval 再跑，
  不会叠加成两轮并发扫同一批（虽然 `clearLot` 乐观校验 + 流水唯一键能兜住，但没必要制造冲突）。

锁是包内可见的，测试直接占用它来构造「正在跑」的确定性场景，不用真的制造慢查询。

## 4. 代码改动

| 文件 | 改动 |
| --- | --- |
| `expiry/PointExpireScheduler.java` | 抽出 `RunResult runOnce()`：加锁、计时、记账、写 `nextRunAt` 与 `lastExpiredBatches`；`expireSafely()` 只做委托 |
| `expiry/PointExpireMetrics.java` | 增加 `runs()`/`failures()` 读数（`Counter.count()`，注册表为空时返回 0） |
| `expiry/PointExpireEndpoint.java`（新） | `@Endpoint(id="point-expiry")`，`@ReadOperation` 快照 + `@WriteOperation` 触发 |
| `expiry/PointExpireProperties.java` | 增加嵌套 `Admin { enabled=false }` |
| `expiry/PointExpireConfiguration.java` | 嵌套 `@ConditionalOnClass(name="…endpoint.annotation.Endpoint")` + `@ConditionalOnProperty(admin.enabled)` 的装配，没装 actuator 的服务不会启动失败 |

## 5. 测试

`PointExpireSchedulerTest` +4 例（同一个 MySQL 容器，不起 Spring）：

1. `endpointReportsSnapshotBeforeAnyRound`：一次没跑过时 `runs=0`、`nextRunAt=null`、`running=false`。
2. `endpointTriggersRoundAndReportsResult`：有到期批次时触发 → `success=true`、`expiredBatches=1`、
   `runs=1`、`lastExpiredBatches=1`、`nextRunAt` 在 `now+interval` 附近、余额与流水照常变化。
3. `endpointSkipsWhileRoundInFlight`：占用调度器的锁后触发 → `skipped=true`、`runs` 不变。
4. `endpointReportsFailureWithoutThrowing`：把 `point_lot` 改名后触发 → `success=false`、
   `roundFailures=1`、不抛异常，`nextRunAt` 仍然写。

## 6. 验收

- 单模块 + 全量 `verify.sh` 全绿（point 112 → 116，全量 480 → 484）。
- 起真实 `athena-point-service`（MySQL 容器，`athena.point.expiry.enabled=true`，
  `athena.point.expiry.admin.enabled=true`，exposure 带 `point-expiry`）：
  `GET /actuator/point-expiry` 返回快照，`POST` 返回 `success=true` 且 `runs` +1；
  不带 admin 开关启动时路径 404（钉住「默认关闭」）。
