# 下单幂等表归档（order-service，`order_request`）

## 1. 问题

[下单入口幂等](order-idempotent.md) 让每次下单先往 `order_request` 插一行占号。这张表和 `stock_deduct` 一样**只增不删**：日均 10 万单就是每天 10 万行，一年 3600 万行。代价有两块：

- `uk_request_no` 索引越来越大，占号插入这条必经路径的 B+ 树层级变深；
- 表本身没有业务价值——幂等只需要覆盖「重发可能发生的那个时间窗」，两年前的那个 `requestNo` 不会再有人提交。

所以需要一个后台任务按保留窗口把老行删掉。清理策略在 [下单入口幂等](order-idempotent.md) 第 4 节留成了后续项，这篇补上。

## 2. 口径

| 决定 | 值 |
| --- | --- |
| 开关 | `athena.order.request-archive.enabled`，**默认 false**，k8s 里显式打开 |
| 保留窗口 | `retention=30d`（下限 1 天） |
| 跑批间隔 | `interval=1h` |
| 单批 / 单轮 | `batch-size=1000`、`max-batches=20`，单轮最多删 2 万行 |
| 删除条件 | `order_id IS NOT NULL AND created_at < cutoff` |
| 指标 | `athena.order.request.archive{result=deleted\|failed}`、`athena.order.request.rows` |
| 告警 | 归档失败 1h 内 > 0 持续 10m；表行数 > 500 万持续 6h |

**为什么默认关闭**：删掉的键等于不再去重。迟到的重发（弱网重试、网关超时重发）如果落在一个已经被删掉的号上，会被当成新请求，再下一单、再扣一次库存。这个风险必须由部署方显式承担，不能靠默认值替他决定。

**为什么保留窗口下限是 1 天**：一天内的窗口基本可以断定是配置写错（比如把 `30d` 写成 `30m`）。校验放在装配期，配错直接启动失败，比让它悄悄删掉所有幂等键安全。

## 3. 为什么比 `stock_deduct` 多一个 `order_id IS NOT NULL`

`stock_deduct` 的删除条件只有 `created_at < cutoff`。`order_request` 不能这么说：它的 `order_id` 在「占号」和「回填」之间是 NULL。

正常情况下 NULL 只存在于未提交事务里，归档看不到它（MVCC）。但把条件写全更稳：**只删已经被完成受理的行**。一行 `order_id` 为 NULL 的老记录如果真被留下（历史脏数据、手工插入、异常路径），归档也不该替它做决定——那种行意味着「有人占了号但没下成单」，属于要人工看的数据，删了就查不出来了。

## 4. 流程

```
每 interval：
  cutoff = OrderTimes.now() - retention        # LocalDateTime，北京墙钟
  for round in 1..maxBatches:
      n = DELETE FROM order_request WHERE order_id IS NOT NULL AND created_at < cutoff LIMIT batchSize
      total += n
      if n < batchSize: break          # 窗口外已清完，不用跑满
  metrics.deleted += total
  metrics.rows = COUNT(*)              # 每轮采样一次
```

`cutoff` 是 `LocalDateTime` 而不是 `Instant`：`created_at` 由 `OrderServiceImpl` 用 `OrderTimes.now()` 写北京墙钟，两边必须同源。以前 `archiveOnce` 收 `Instant` 再 `Timestamp.from` 绑参，Connector/J 会按 JVM 时区把 cutoff 再折一次——UTC 部署下 cutoff 比行数据早 8 小时，30 天窗口实际变成 30 天 8 小时（窗口外的行多留 8 小时）。类型收成 `LocalDateTime` 之后这条路径上根本拿不到 `Instant`，详见[其余服务的时间口径排查](time-zone-audit.md) 的 D1。

顺带记一个精度事实：`order_request.created_at` 是 `DATETIME`（**0 位小数**），精度只到秒，不像 `stock_ledger` / `alert_event` 的 `DATETIME(3)`。所以归档的边界用例按秒造（`cutoff-1s` / 正好 `cutoff` / `cutoff+1s`），不按毫秒。

删不满一批就提前结束：说明窗口外已经清空，继续跑只是空转 19 次 `DELETE`。

失败（表不存在、数据库抖、从库只读）只记日志并给 `result=failed` 计数，不抛出——一次抖动不能把定时任务打死，`SmartLifecycle` 里的线程更不该因为有异常就退出。这也是 [积分过期](../design/point-expiry.md)、[幂等表归档](stock-deduct-archive.md) 一致的写法。

## 5. 表结构

不新建表，只依赖 [下单入口幂等](order-idempotent.md) 的 `order_request`：

```sql
CREATE TABLE IF NOT EXISTS order_request (
  id         BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
  request_no VARCHAR(64) NOT NULL COMMENT '调用方生成的幂等键',
  order_id   INT         NULL COMMENT '受理后回填的订单号；未回填说明还没走完',
  created_at DATETIME    NOT NULL COMMENT '创建时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_request_no (request_no)
) COMMENT '下单请求幂等记录';
```

归档靠 `created_at` 扫描。目前没有索引，`created_at` 上的范围扫描会走全表；表规模被归档压在「日均单量 × 30 天」这个量级时（演示量级几万行，真实十万级日单量约 300 万行）一轮全扫是可以接受的，但如果日后把窗口拉长到 90 天以上，应该补 `idx_created_at`——那时候先用 `EXPLAIN` 确认，不要凭感觉加索引，因为幂等表是写多读少的，多一个二级索引就是每次插入多一次随机写。

## 6. 配置

```yaml
athena:
  order:
    request-archive:
      enabled: false          # 生产显式打开
      retention: 30d
      interval: 1h
      batch-size: 1000
      max-batches: 20
```

k8s 里只在 `athena-order` 容器加一条环境变量，**不进共享 ConfigMap**：

```yaml
env:
  - name: ATHENA_ORDER_REQUEST_ARCHIVE_ENABLED
    value: "true"
```

## 7. 指标与告警

| 指标 | 类型 | 含义 |
| --- | --- | --- |
| `athena.order.request.archive{result="deleted"}` | Counter | 累计删除行数 |
| `athena.order.request.archive{result="failed"}` | Counter | 失败轮数（失败也计数，否则「删不动」在监控上看不出来） |
| `athena.order.request.rows` | Gauge | 表当前行数，每轮归档后采样一次 |

行数不进 Gauge 的 supplier：`COUNT(*)` 要扫索引，放进 supplier 等于每次抓取都算一遍。一轮采样一次足够看趋势。

`deploy/monitoring/prometheus/rules/athena-order-request.yml`：

- `AthenaOrderRequestArchiveFailed`：`increase(athena_order_request_archive_total{result="failed"}[1h]) > 0` 持续 10m；
- `AthenaOrderRequestTableGrowing`：`athena_order_request_rows > 5000000` 持续 6h。行数只增不减通常不是「订单变多」，而是调用方每次都用新号（幂等键用错），这时归档删得再多也追不上写入——阈值必须按真实单量调，不要照抄 500 万。

## 8. 测试

`OrderRequestArchiveTest`（真实 MySQL，不起 Spring 上下文，归档只有 `JdbcTemplate` 一个依赖）：

- 只删窗口外的行：40 天前删掉，10 天前、正好等于 cutoff 的保留；
- `order_id IS NULL` 的老行**不删**（这是本组件和 `stock_deduct` 的关键差异）；
- 分批：`batch=2`、`maxBatches=3`，7 条过期一轮删 6 条，第二轮删完；
- 窗口外没行时返回 0；
- Counter 累计、Gauge 每轮采样；
- 表不存在时 scheduler 只记日志、`failed` +1；
- scheduler 跑一轮就是按 `retention` 删（30 天前没了、29 天前还在）；
- 配置校验：`batch-size<=0`、`max-batches<=0`、`retention<1d`、`interval<=0`、表名非法一律启动即失败。

`OrderDeploymentSwitchTest`（snakeyaml 读清单）：`athena-order` 打开了开关、共享 `athena-env` 里没有这条、别的 Deployment 也没带。

## 9. 已知取舍

- **删早了会重复下单**。保留窗口必须长于「一次下单最晚可能被重发」的间隔。弱网、离线补单这种场景可能拖到几小时甚至一天，30 天是安全余量。
- **归档不补历史**。打开开关后从当前时间往前算窗口，老数据按 30 天窗口逐轮消化，不会因为第一次运行就一次删干净。
- **没有 `idx_created_at`**。理由见第 5 节，等窗口真的拉长再说。
- **删除和下单抢同一把行锁**。归档删的是老行，下单插的是新行，范围不重叠；但 `DELETE ... LIMIT` 仍会持有区间锁，`batch-size` 控制在千级就是为了让单次锁时间足够短。
