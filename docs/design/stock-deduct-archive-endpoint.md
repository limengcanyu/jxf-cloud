# 库存扣减幂等表归档：管理端点（读数 + 手动触发一轮）

## 1. 为什么做

归档任务（`StockDeductArchiveScheduler` + `StockDeductArchiver`）已有三个指标：删除行数、失败轮数、
表当前行数，但拿不到「它还跑不跑、上一轮删了多少、下一轮什么时候」。上一件给积分过期任务做了
`/actuator/point-expiry`，这一件把同一套入口给库存这一侧，口径完全对齐。

归档停了的后果比过期任务更隐蔽：`rows` 只增不减的告警要到「明显异常」才响，而运维想立刻确认
「是不是真的没跑」，最直接的办法是让它现在跑一轮。

## 2. 端点设计

| 项 | 取值 |
| --- | --- |
| 端点 id | `stock-deduct-archive`（`/actuator/stock-deduct-archive`） |
| 装配开关 | `athena.stock.deduct-archive.admin.enabled=true`，默认 `false` |
| 暴露 | 还需把 `stock-deduct-archive` 加进 `management.endpoints.web.exposure.include` |
| 读操作 | `GET`：`running`、`inFlight`、`retention`、`interval`、`deletedTotal`、`failedRounds`、`rows`、`lastDeleted`、`lastRunMillis`、`nextRunAt` |
| 写操作 | `POST`：同步跑一轮，返回 `skipped`/`success`/`deleted`/`rows`/`durationMillis` |

两处与其他任务端点一致的决定：

1. **不排队。** 已有轮次在跑时 `tryLock` 失败即回 `skipped=true`，运维要的是「现在能不能跑」。
2. **失败不 5xx。** 整轮抛异常（表缺失、数据库不可用）返回 `success=false`，失败已进
   `athena.stock.deduct.archive{result="failed"}` 与日志；查任务状态不该因为任务坏了变成 500。

`nextRunAt` 与积分过期同语义：每轮结束（成功或失败）置为 `结束时间 + interval`，一次没跑过为 `null`。
`lastDeleted` 记最近一轮删掉的行数，失败轮为 0。

## 3. 代码改动

| 文件 | 改动 |
| --- | --- |
| `archive/StockDeductArchiveScheduler.java` | 抽出 `RunResult runOnce()`：`ReentrantLock.tryLock` 串行化定时线程与触发线程；`finally` 里写 `nextRunAt`；记录 `lastDeleted` 与最近一轮耗时 |
| `archive/StockDeductArchiveMetrics.java` | 新增 `athena.stock.deduct.archive.duration`（Gauge，秒）；补 `deletedRows()`/`failedRounds()`/`lastRunMillis()` 读数 |
| `archive/StockDeductArchiveEndpoint.java`（新） | `@Endpoint(id="stock-deduct-archive")`：快照 + 触发 |
| `archive/StockDeductArchiveProperties.java` | 新增嵌套 `Admin { enabled=false }` |
| `archive/StockDeductArchiveConfiguration.java` | 嵌套 `@ConditionalOnClass(…Endpoint)` + `@ConditionalOnProperty(admin.enabled)` 装配 |

不新增 `runs` 计数器：`nextRunAt` 能回答「跑没跑过」，删除行数与失败轮数已有，再加一个计数器
只会让指标面变大而没有新信息——这点与过期任务不同，那边没有别的单调量能证明任务活着。

## 4. 测试

`StockDeductArchiveTest` +4 例（同一个 MySQL 容器，不起 Spring）：

1. 未跑过：快照 `deletedTotal=0`、`failedRounds=0`、`rows=0`、`nextRunAt=null`、`inFlight=false`。
2. 触发一轮：40 天前的删掉、10 天前的保留，`deleted=1`、`rows=1`，快照读数同步。
3. 另一线程持锁：`skipped=true`，删除与轮数都不变。
4. 表缺失：`success=false`、`failedRounds=1`、`nextRunAt` 仍写、不抛。

## 5. 验收

- 单模块 + 全量 `verify.sh` 全绿（stock 36 → 40，全量 484 → 488）。
- 真实 HTTP：`java -jar` 起 stock-service（MySQL 容器，开 `deduct-archive.enabled` 与 `admin.enabled`，
  exposure 带 `stock-deduct-archive`），`GET` 拿快照、`POST` 返回 `deleted>=1` 且 `rows` 下降；
  不开 `admin.enabled` 的同配置实例该路径 404。
