# 下单幂等表归档：管理端点（读数 + 手动触发一轮）

## 1. 为什么做

下单幂等表归档（`OrderRequestArchiveScheduler` + `OrderRequestArchiver`）只会删窗口外且
`order_id` 已回填的行，比库存归档多一条 `order_id IS NOT NULL` 的约束。它有删除量、失败轮数、
表行数三个指标，但没有「跑没跑过、上一轮删了多少、下一轮什么时候」——和库存归档一样，
运维遇到「归档停了」只能改配置重启验证。

这一件补齐第三个后台任务的运维入口，口径与 `/actuator/point-expiry`、
`/actuator/stock-deduct-archive` 完全一致。

## 2. 端点设计

| 项 | 取值 |
| --- | --- |
| 端点 id | `order-request-archive`（`/actuator/order-request-archive`） |
| 装配开关 | `athena.order.request-archive.admin.enabled=true`，默认 `false` |
| 暴露 | 还需把 `order-request-archive` 加进 `management.endpoints.web.exposure.include` |
| 读操作 | `GET`：`running`、`inFlight`、`retention`、`interval`、`deletedTotal`、`failedRounds`、`rows`、`lastDeleted`、`lastRunMillis`、`nextRunAt` |
| 写操作 | `POST`：同步跑一轮，返回 `skipped`/`success`/`deleted`/`rows`/`durationMillis` |

与其他两个任务一致：不排队（已有轮次在跑返回 `skipped=true`），失败不 5xx（返回
`success=false`，失败进 `athena.order.request.archive{result="failed"}`）。

**`order_id IS NULL` 的行不会被手动触发删掉**——这是既有归档语义，端点只负责「现在跑一轮」，
不给它加任何绕过条件的参数。占号没下成单的行是该由人工处理的数据。

## 3. 代码改动

| 文件 | 改动 |
| --- | --- |
| `archive/OrderRequestArchiveScheduler.java` | 抽出 `RunResult runOnce()`：`ReentrantLock.tryLock` + `finally` 写 `nextRunAt`，记 `lastDeleted` 与最近一轮耗时 |
| `archive/OrderRequestArchiveMetrics.java` | 新增 `athena.order.request.archive.duration`（Gauge，秒）与读数方法 |
| `archive/OrderRequestArchiveEndpoint.java`（新） | `@Endpoint(id="order-request-archive")` |
| `archive/OrderRequestArchiveProperties.java` | 新增嵌套 `Admin { enabled=false }` |
| `archive/OrderRequestArchiveConfiguration.java` | 嵌套 `@ConditionalOnClass(…Endpoint)` + `@ConditionalOnProperty(admin.enabled)` |

## 4. 测试

`OrderRequestArchiveTest` +4 例：

1. 未跑过：`deletedTotal=0`、`rows=0`、`nextRunAt=null`。
2. 触发一轮：40 天前且 `order_id` 已回填的删掉；10 天前的、以及 40 天前但 `order_id` 为空的都保留。
3. 另一线程持锁：`skipped=true`，行数不变。
4. 表缺失：`success=false`、`failedRounds=1`、`nextRunAt` 仍写、不抛。

## 5. 验收

- 单模块 + 全量 `verify.sh` 全绿（order 34 → 38，全量 488 → 492）。
- 真实 HTTP：起 order-service（MySQL 容器），`POST /actuator/order-request-archive` 返回 `deleted>=1`，
  占号行仍在；不开 `admin.enabled` 的实例该路径 404。
