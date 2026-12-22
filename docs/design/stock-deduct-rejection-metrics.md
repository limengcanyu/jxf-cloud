# 库存扣减拒绝原因计数

## 1. 为什么做

`athena-stock-service` 只有两个计数器：扣减成功、扣减失败。排查「为什么扣不动」时得翻日志，
而日志里 400（参数错）、404（商品不存在）、409（库存不足）混在一堆，看不出是哪一个在涨。

订单侧已经做了 `athena.order.request.rejected{reason=…}`（见 `order-rejection-metrics.md`），
库存侧是同构问题：HTTP 状态码只表达「失败」，不表达「为什么失败」。这一件把库存侧的失败原因
也拆成闭集，两边的 `insufficient` 口径对齐，之后一张面板就能看到
「订单说库存不足」和「库房说库存不足」是不是同一个数。

## 2. 指标

```
athena_stock_deduct_rejected_total{reason="<闭集>"}
```

Micrometer 名 `athena.stock.deduct.rejected`，Counter，只增不减。

## 3. reason 取值

| reason | 触发点 | HTTP | 说明 |
| --- | --- | --- | --- |
| `invalid-body` | `request == null` | 400 | 缺请求体 |
| `invalid-deduct-no` | `deductNo` 空白或超 64 | 400 | 幂等键不合格，调用方生成错了 |
| `invalid-commodity-code` | `commodityCode` 空白或超 64 | 400 | |
| `invalid-count` | `count` 为 null / `< 1` / `> 1_000_000` | 400 | 三个分支同一个 reason：对使用者都是「数量填错了」 |
| `not-found` | 条件 UPDATE 影响 0 行且查不到该商品 | 404 | 商品没建库存记录，不是库存不足 |
| `insufficient` | 条件 UPDATE 影响 0 行但商品存在 | 409 | **业务结果**，补货后同一个 `deductNo` 还能重试 |
| `deduct-no-reused` | 撞 `uk_deduct_no`，但库里那行的 `commodity_code`/`count` 与本次不同 | 409 | 调用方把幂等键复用了，见[同一个 deductNo 换了商品或数量](stock-deduct-payload.md) |

## 4. 明确不计数的情况

- **幂等命中**（撞 `uk_deduct_no`，且商品与数量都对得上，返回 `applied=false`）：这是成功响应，
  不是拒绝。和订单侧的「重放成功不计数」保持同一口径——指标回答的是「有多少请求被挡回去」。
  注意与下面这条分开：撞键但参数变了不是命中，是 `deduct-no-reused`。
- **键复用**（撞 `uk_deduct_no`，参数却变了）：这是**拒绝**，记 `deduct-no-reused`。
  打回一次请求就算一次，哪怕库里的老凭证毫发无损。
- **`product-2` 的 Seata 演示分支**（抛 `RuntimeException` 转 500）：那是故障注入，
  不是业务拒绝；混进来会让演示环境的拒绝率永远偏高。
- **数据库异常 / 连接池超时**：这类由 JVM 层指标（`hikaricp_*`、`http_server_requests_seconds`）
  反映，不塞进业务拒绝指标。

## 5. 为什么不复用订单侧指标名

指标带 `athena.<service>.<接口>.<动作>` 前缀是仓库既有约定（`athena.order.request.*`、
`athena.outbox.patrol.*`）。库存侧复用订单的名字会让「哪个服务在拒绝」消失，
而这两边的 `insufficient` 恰好是最需要对比的一对。

## 6. 不加告警

和订单侧一致：拒绝率高通常是调用方参数错或真没货，不是需要半夜叫人的故障。
真要看，用查询：

```promql
sum by (reason) (rate(athena_stock_deduct_rejected_total[5m]))
```

## 7. 验收

- 七个 reason 各有一条 series，标签是常量不是异常文案（文案里带库存数字，做标签就是无界基数）。
- 幂等命中与扣减成功都不产生 series。
- 有效性实测：把 `not-found` 与 `insufficient` 合成一个 reason，对应用例必须变红。