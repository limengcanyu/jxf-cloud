# 库存扣减幂等表的归档任务（stock-service）

## 1. 问题

`stock_deduct` 只增不删。下单链路每单写一行，一天几万单就是一年千万行量级。这张表的唯一用途是「最近有没有见过这个 `deductNo`」，它不需要永久保存：

- 表越大，`uk_deduct_no` 的索引越高，每次扣减前的插入都更慢；
- 备份和 binlog 跟着变大，恢复到某个时间点要搬一堆早已无用的幂等键。

但删早了有真实风险：**删掉的键等于不再去重**。一个比保留窗口更晚到达的重试会被当成新扣减，凭空再扣一次货。所以保留窗口必须长于「同一笔扣减最晚可能被重放」的间隔。

## 2. 口径

| 决定 | 值 | 理由 |
| --- | --- | --- |
| 默认是否开启 | **关闭** | 它会删数据，和积分过期任务同一档：必须显式打开 |
| 保留窗口 | 30 天 | Seata 分支重试、人工补单、死信补投都在小时级；30 天留足余量 |
| 最短保留 | 1 天 | 低于这个值基本可以断定是配置写错，构造时直接拒绝 |
| 跑批间隔 | 1 小时 | 归档不是实时需求，一小时一次足够 |
| 单批行数 | 1000 | 配合 `DELETE ... LIMIT`，避免长事务锁住大范围行 |
| 单轮最多批数 | 20 | 积压再多也分摊到多轮，单轮最多删 2 万行 |

配置前缀 `athena.stock.deduct-archive`：`enabled`、`retention`、`interval`、`batch-size`、`max-batches`。

## 3. 实现

- `StockDeductArchiver`：`archiveOnce(LocalDateTime cutoff)` 循环执行
  `DELETE FROM stock_deduct WHERE created_at < ? LIMIT ?`，删不满一批就提前结束（窗口外已清完），返回总删除数。

  cutoff 的类型是 `LocalDateTime` 而不是 `Instant`：库里的 `created_at` 是无时区的 `DATETIME`，
  存的是业务时区（`Asia/Shanghai`）墙钟。传 `Instant` 交给 Connector/J 折算，会按 **JVM 默认时区**
  再算一次，同一份代码在 UTC 的 CI 上窗口比本机宽 8 小时（见[库存时间口径](stock-time-zone.md)）。
- `StockDeductArchiveScheduler`：`SmartLifecycle` + 单线程 `scheduleWithFixedDelay`，与积分过期、对账任务同一套写法——不依赖 `@EnableScheduling`，单轮异常只记日志，不让一次数据库抖动把任务打死。cutoff 由 `StockTimes.now().minus(retention)` 算出。
- 归档本身就是**按时间的幂等操作**：重复跑同一个 cutoff 只会影响更少的行，不需要额外状态表。
- 表名只允许 `[A-Za-z0-9_]+`，拼接 SQL 前校验——和 `JdbcMessageDeduplicator` 的写法保持一致。

## 4. 风险与边界

- **上限是「保留窗口」，不是「永久」**。如果有超过 30 天还在重放的扣减（理论上不该发生），归档后就可能重复扣。这是明确取舍：永不删除的表在大促期间会比偶尔重复扣更早出问题。
- 归档不区分商品/订单，只按 `created_at`；`idx_commodity_created` 让「按商品排查某段时间的重放」在归档前仍然可用。
- 不做「归档到冷表」：幂等键没有审计价值，判过重放原因的记录留在日志里（`扣减幂等命中`）就够了。

## 5. 指标与告警

`StockDeductArchiveMetrics` 注册两个东西：

| 指标 | 类型 | 含义 |
| --- | --- | --- |
| `athena_stock_deduct_archive_total{result="deleted"}` | Counter | 累计删除行数 |
| `athena_stock_deduct_archive_total{result="failed"}` | Counter | 归档失败轮数 |
| `athena_stock_deduct_rows` | Gauge | 幂等表当前行数，**每轮归档后采样一次** |

几点说明：

- **失败也要计数**。只记「删了多少」，删不动的时候监控上就是一条平线，和「本来就没东西删」分不开。
- **行数用一轮采样，不放进 Gauge 的 supplier**。InnoDB 的 `COUNT(*)` 要扫索引，Gauge 的 supplier 在每次被抓取时都会执行，等于把一次全表扫描摊到每个抓取周期上。改成归档时查一次、Gauge 只读一个 `AtomicLong`。
- **行数只增不减通常不是「订单变多」**，而是调用方每次都用新键（`deductNo` 用 UUID 而不是订单主键）。这时候删得再多也追不上写入，要去看调用方。

告警规则在 `deploy/monitoring/prometheus/rules/athena-stock-deduct.yml`（`promtool check rules` 通过，2 条）：

- `AthenaStockDeductArchiveFailed`：`increase(athena_stock_deduct_archive_total{result="failed"}[1h]) > 0` 持续 10 分钟——表名不存在或数据库不可用时持续触发。
- `AthenaStockDeductTableGrowing`：`athena_stock_deduct_rows > 5000000` 持续 6 小时。阈值按「日均单量 × 保留天数」估，仓库演示量级取 500 万；真实业务按自己单量调，不要照抄。

## 6. 部署

在 `deploy/kubernetes/40-business-services.yaml` 的 `athena-stock` 容器上单独加：

```yaml
env:
  - name: ATHENA_STOCK_DEDUCT_ARCHIVE_ENABLED
    value: "true"
```

**不写进共享 ConfigMap `athena-env`**：所有服务都 `envFrom` 它，写进去等于给每个服务都开一遍。清单由 `StockDeploymentSwitchTest` 守着——开关漏了、写成错名、或跑到别的 Deployment 上都会变红。

## 7. 测试

`StockDeductArchiveTest`（真实 MySQL，不起 Spring 上下文）：

- 40 天前的行删掉，10 天前的保留，正好等于 cutoff 的保留（`<` 而不是 `<=`）；
- `batch-size=2`、`max-batches=3` 时 7 条过期行一轮只删 6 条，再跑一轮删掉剩下 1 条——分批被真正执行；
- 窗口外没有行时返回 0；
- 表不存在时 scheduler 的 `archiveSafely` 只记日志不抛出（一次数据库故障不能把任务打死）；
- 构造参数校验：`batch-size<=0`、`max-batches<=0`、`retention<1 天`、非法表名都抛 `IllegalArgumentException`；
- **指标**：两轮共删 4 条后 `result=deleted` 累计为 4；5 条里删 3 条后行数 Gauge 读数为 2；表不存在时 `result=failed` 计数为 1 且 `deleted` 仍为 0。

`StockDeploymentSwitchTest`（读清单，不起 Spring）：`athena-stock` 的 env 必须含 `ATHENA_STOCK_DEDUCT_ARCHIVE_ENABLED=true`；共享 ConfigMap `athena-env` 不得出现 `ATHENA_STOCK_`；其他 Deployment 不得打开它。

## 8. 验收

```bash
./scripts/verify.sh -m athena-stock-service

# 手工观察（开日志 DEBUG 或看 info）
# athena-stock 启动日志应出现：库存扣减幂等表归档已启动，保留 PT720H，间隔 3600000 ms
```
