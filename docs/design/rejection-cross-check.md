# 库存不足的两端对账告警

## 1. 问题

同一个「没货了」，两处各记一次：

- order-service：调用库存拿到 409，记 `athena.order.request.rejected{reason="stock-insufficient"}`
- stock-service：条件更新 0 行且商品存在，记 `athena.stock.deduct.rejected{reason="insufficient"}`

正常情况两条速率应该同形。**不同形就说明有一批「订单被告知没货」的请求，库存服务根本没记录**——
中间的网关 503/504、熔断降级、连接池耗尽都会造成这种丢失。这时候光看订单侧，
你只知道「库存不足变多了」，其实货可能还有，是请求没走到。

## 2. 口径

两条 recording rule 把两侧各自的 reason 收敛成一个无标签序列，再做差：

```promql
athena:order_stock_insufficient:rate5m
  = sum(rate(athena_order_request_rejected_total{reason="stock-insufficient"}[5m]))

athena:stock_insufficient:rate5m
  = sum(rate(athena_stock_deduct_rejected_total{reason="insufficient"}[5m]))
```

告警条件：

```promql
athena:order_stock_insufficient:rate5m
  - (athena:stock_insufficient:rate5m or vector(0))
  > 0.2
```

- `or vector(0)`：库存侧一条 `insufficient` 都没有时（整个 series 不存在），按 0 处理。
  不加这一句，差值在右侧为空时整体为空，恰恰漏掉「库存侧完全没有记录」这种最该报的情况。
- `0.2` 次/秒 ≈ 每分钟 12 次。两侧各打一次点，抓取时间戳有偏差会带来很小的抖动，
  这个阈值足够盖住；真要更灵敏就调小，但别低于 0.05。
- `for: 10m`：两分钟的差可能是抓取错位，十分钟的差是持续的。

## 3. 为什么只有这一个方向

反向（库存侧多、订单侧少）不告警：库存还可能被别的调用方直接打（运维脚本、压测、手工补扣），
那是它们自己的事，不代表丢了请求。只报「订单说了没货、库存却没记」这个方向，
因为它意味着订单侧的结论建立在没到达的调用上。

## 4. 与「网关下游失败」告警的关系

不重复：`AthenaGatewayDownstreamUnavailable/Timeout` 报的是网关这一层转 503/504 的次数，
是**因**；这条报的是订单侧结论与库存侧事实的**差**。熔断降级记在订单侧
`downstream-unavailable`（不经网关），网关告警看不到它，这条能看到。

## 5. 不覆盖的情况

- 库存服务整体挂掉：订单侧记的是 `downstream-unavailable` 而不是 `stock-insufficient`，
  这条自然不燃；由网关/熔断侧的告警负责。
- 库存扣减在订单之后又成功了（事务回滚后重试）：短暂的不等会在 10 分钟后自愈。

## 6. 验证

`promtool test rules` 的用例在 `deploy/monitoring/prometheus/tests/rejection-cross-check.test.yml`：

1. 两侧都 0.5/s → 不告警
2. 订单 0.5/s、库存为 0（series 不存在或恒为 0）→ 10 分钟后告警
3. 订单 0、库存 0.5/s → 告警（反向不管，故意不报）

跑法：

```bash
docker run --rm -v "$PWD/deploy/monitoring/prometheus:/p:ro" \
  --entrypoint promtool prom/prometheus:v3.5.0 test rules /p/tests/rejection-cross-check.test.yml
```

`scripts/verify.sh` 的 `[prometheus]` 一步会在 `promtool` 在 PATH 上时自动跑规则与用例校验，
没装则打印 docker 兜底命令后跳过。