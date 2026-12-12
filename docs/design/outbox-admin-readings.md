# outbox 管理端点带上巡检与归档读数（reliable-message，`/actuator/outbox`）

## 1. 问题

[outbox 补偿巡检](outbox-patrol.md) 与 [outbox 表归档](outbox-archive.md) 的产出都只有 Prometheus 指标。两种场景下拿不到：

- 本地联调、单机排障没有 Prometheus，只能翻日志猜「有没有滞留、表多大」；
- 出故障时第一反应是 `curl /actuator/outbox` 看状态计数，但那个响应里只有 `pending/sending/sent/failed` 四个数和死信摘要，"有多少条已经超期没人动" 得再去 Grafana 找。

管理端点已经在手边，把两个读数接进去，一条 curl 就能判断「是没消息，还是消息动不了，还是表没清」。

## 2. 口径

| 决定 | 值 |
| --- | --- |
| 暴露方式 | 加在现有 `GET /actuator/outbox` 概览里，新增 `patrol`、`archive` 两个对象字段 |
| 开关 | 仍由 `athena.reliable-message.admin.enabled` 控制（默认关），不新增开关 |
| 未装配时 | 字段为 `null`，不是 `{}` 也不是 0——「没开」和「是 0」必须能分清 |
| 新接口 | 无。写操作（重投）不变 |

**为什么不新增 `/actuator/outbox-patrol`**：运维排障时关心的是同一件事——消息有没有卡住。拆成两个端点只会让人多点一次，还得多记一个路径。响应变大几十字节，代价可以忽略。

**为什么 `null` 而不是 0**：巡检关掉（`patrol.enabled=false`）时滞留条数不是 0，是「没人看」。归档默认关，`rows=0` 会被误读成「表是空的」。所以：`patrol: null` = 巡检没跑；`patrol.stalePending: 0` = 跑了，当前没有滞留。

## 3. 数据来源

不新增查询，直接读两个指标持有类的内存值（都是上一轮的快照，不是实时查询）：

| JSON 字段 | 来源 | 含义 |
| --- | --- | --- |
| `patrol.stalePending` | `OutboxPatrolMetrics` | 超过 `pending-stale` 仍在等投递的条数 |
| `patrol.staleSending` | `OutboxPatrolMetrics` | 超过 `sending-stale` 仍被锁住的条数（僵死锁） |
| `patrol.deadAgeSeconds` | `OutboxPatrolMetrics` | 最老死信滞留秒数，无死信为 0 |
| `patrol.failures` | `OutboxPatrolMetrics` | 巡检自身失败轮数 |
| `archive.deleted` | `OutboxArchiveMetrics` | 累计删除行数 |
| `archive.failed` | `OutboxArchiveMetrics` | 归档失败轮数 |
| `archive.rows` | `OutboxArchiveMetrics` | 上一轮归档后采样的表行数 |

两个类各加一个 `public Snapshot snapshot()`，把包内 `AtomicLong` 打成不可变 record。端点只依赖这个 record，不碰内部字段。

**读数会滞后，最多一个 `interval`**：巡检默认 1 分钟、归档默认 1 小时。所以 `rows` 可能是 59 分钟前的。这一点必须在文档和字段语义里写清——想知道实时行数应该直接 `SELECT COUNT(*)`，端点给的是趋势判断。同理 `patrol` 读数是上一轮巡检结果；如果 `patrol.failures` 一直涨，说明这些滞留数字本身不可信。

## 4. 装配

端点构造函数加两个 `ObjectProvider`：

```java
OutboxAdminEndpoint outboxAdminEndpoint(OutboxStore outboxStore, ReliableMessageProperties properties,
                                        ObjectProvider<OutboxPatrolMetrics> patrolMetrics,
                                        ObjectProvider<OutboxArchiveMetrics> archiveMetrics)
```

用 `ObjectProvider` 而不是直接注入：巡检可以被关掉（`patrol.enabled=false`），归档默认关，直接注入会让「打开 admin 但关掉巡检」的服务启动失败。`ObjectProvider.getIfAvailable()` 拿不到就是 `null`，正好对应第 2 节的语义。

顺带说明为什么不是 `@Autowired(required=false)` 字段注入：这个端点是纯 POJO，构造函数注入让单测可以直接 `new`，不用起上下文——现有 `OutboxAdminEndpointTest` 就是这种写法。

## 5. 响应示例

巡检开着、归档关掉：

```json
{
  "supported": true,
  "pending": 2, "sending": 0, "sent": 18432, "failed": 1,
  "patrol": {"stalePending": 2, "staleSending": 0, "deadAgeSeconds": 7200, "failures": 0},
  "archive": null,
  "deadLetters": [{"id": 77, "messageId": "http-dead", "topic": "point.increase", "retryCount": 5,
                   "lastError": "boom", "updatedAt": "2026-12-12T02:11:03Z"}]
}
```

读法：`pending=2` 且 `stalePending=2` → 这两条不是排队，是卡住了；`deadAgeSeconds=7200` → 那条死信已经躺了两小时；`archive=null` → 归档没开，`sent=18432` 还会继续涨。

## 6. 测试

`OutboxAdminEndpointTest`（真实 MySQL）新增两例：

- 巡检与归档读数都装配时，概览里带上 `patrol.stalePending/staleSending/deadAgeSeconds/failures` 与 `archive.deleted/failed/rows`，数值与 `record*` 写入的一致；
- 两个 provider 都拿不到时，`patrol`、`archive` 都是 `null`，其余字段照常返回（不能因为读数为空就退化成 `supported=false`）。

`OutboxAdminHttpTest`（真实 Tomcat）在现有读操作用例里补断言：响应体含 `"patrol":{"stalePending":`；该用例的上下文没开归档，所以还要断言 `"archive":null`——这条正是「没开」与「是 0」的区分。

## 7. 已知取舍

- **读数是上一轮快照，不是实时**。实时查询会把 actuator 变成数据库压力源，且 patrol 的 `MIN(updated_at)` 本身是全表扫描。
- **字段只增不改**。`Overview` 是 record，加字段不会破坏已有消费方（运维脚本按 JSON 取字段）；如果以后要改语义（比如 `rows` 改成实时），应该加新字段而不是改老字段。
- **不暴露「下一轮什么时候跑」**。定时器是 `scheduleWithFixedDelay`，下一次时间取决于上一轮耗时，报一个近似值反而误导。
- **`patrol.failures` 是累计值**。要判断「现在还在失败」看它涨不涨，不是看它非 0——一次数据库抖动留下的 1 会一直在。