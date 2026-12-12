# outbox 归档：按 topic 分档保留

## 1. 问题

归档只有一个 `retention`，所有 topic 一个窗口。落到真实流量上会同时出现两个方向的错：

- **高频 topic 撑表**：`order.created` 一天几万条，30 天就是上百万行，`AthenaOutboxTableGrowing`
  （> 200 万行）迟早报；处理办法只能是整张表调短 retention。
- **长尾 topic 凭证提前丢失**：对账、审计类 topic 一天几十条，本来希望留 90 天，但会跟着全局窗口一起被删。

这两种诉求没法用一个数字表达。调小伤害长尾，调大撑爆表。

## 2. 口径

| 配置 | 含义 |
| --- | --- |
| `athena.reliable-message.outbox-archive.retention` | 默认窗口（30 天），**只作用于没有单独配置的 topic** |
| `athena.reliable-message.outbox-archive.retention-by-topic.<topic>` | 该 topic 的窗口，覆盖默认值；可长可短 |
| 下限 | 每档都不小于 1 天，和默认窗口同一条规则 |

两条必须说清楚的行为：

- **默认档删除会排除已配置的 topic**（SQL 里 `topic NOT IN (...)`）。不做这个排除，配置一个 90 天的
  topic 也会在第 30 天被默认档删掉——配置项就变成了摆设。
- **单轮删除总量仍然是 `maxBatches × batchLimit`，被各档共享**。不共享的话，配 5 个 topic
  就会让单轮最坏删除量变成 5 倍，长事务和从库延迟一起回来。预算按配置顺序分配（先覆盖档、后默认档）：
  短窗口的 topic 通常就是积压最狠的那个，优先清它。

## 3. 实现

- `OutboxArchiver` 增加 `Map<String, Duration> retentionByTopic`（顺序用 `LinkedHashMap`，
  预算按声明顺序分配）；`archiveOnce(Instant cutoff)` 改成 `archiveOnce(Instant now, Duration defaultRetention)`，
  窗口由 archiver 自己算——调度器只给「现在」和默认窗口，避免两处各算一遍时间。
- 每档执行同一条分批删除语句，只是一次带 `topic = ?`、一次带 `topic NOT IN (...)`。
- `OutboxArchiveScheduler#archiveSafely` 改为传 `Instant.now()` 与 `retention`。
- 日志按档汇总：`deleted=总数, byTopic={order.created=…}, 默认档=…`，排查「哪个 topic 在涨」不用现查库。

## 4. 测试

`OutboxArchiveTest` 新增四类：

- 短窗口 topic 提前删、默认档只删其余 topic；
- 长窗口 topic 不被默认档误删（这条是 `NOT IN` 的直接证明）；
- `maxBatches=1` 时短窗口档吃完预算，默认档本轮不动、下一轮再删（预算共享）；
- 配置校验：空 topic、小于 1 天的窗口一律拒绝构造。

有效性实测：把默认档 SQL 里的 `topic NOT IN (...)` 去掉，长窗口用例立刻变红；
把预算改成每档独立，共享预算用例变红。

## 5. 取舍

- **不给归档指标加 topic 标签**：topic 是配置项、数量可控，但归档指标是 Counter/Gauge 混合，
  加标签后「表行数」这种全表量也要按 topic 拆，反而失真。哪个 topic 在涨，看日志或直接查表更准。
- **不做「只归档某些 topic」的白名单**：默认档已经是「未配置的 topic 按默认窗口」，语义上等价，
  多一个开关只会让人配出「某些 topic 永不归档」这种隐性增长。
- **不动消费去重表归档**：那张表的行键是 `topic + messageId`，删掉等于「不再去重」，
  和「删投递凭证」是两种风险，不能共用一套窗口语义。