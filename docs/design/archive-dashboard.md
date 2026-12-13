# 归档任务看板：删除量、失败轮数、行数、耗时

## 1. 为什么做

订单与库存两张幂等表的归档任务此前只有 Prometheus 规则（归档失败、行数只增不减），
但 `athena-runtime` 看板里没有任何归档曲线。结果排障只能盯着告警阈值猜：

- 删除量掉到 0，是因为「确实没积压」还是「任务一直报错」——只有把删除量与失败轮数并排放才分得清；
- 行数在涨，是写入变多还是删不掉——行数和删除量对上看一眼就知道；
- 归档从几十毫秒涨到几秒，表在变大，还是索引被改坏了——曲线是唯一证据。

这一件只加面板，不改代码、不加告警（告警已由 `athena-order-request.yml`、
`athena-stock-deduct.yml` 覆盖）。

## 2. 面板口径

新增 `athena-runtime` 看板一行「归档任务」，5 块面板，全部沿用顶部 `job` 变量：

| 面板 | 查询 | 说明 |
| --- | --- | --- |
| 订单归档删除行数（近 1 小时） | `sum(increase(athena_order_request_archive_total{result="deleted"}[1h]))` | 1 小时窗口是为了让默认 1h interval 的任务每轮都能露出一点，不至于大部分时间贴地 |
| 库存归档删除行数（近 1 小时） | `sum(increase(athena_stock_deduct_archive_total{result="deleted"}[1h]))` | 同口径 |
| 归档失败轮数（近 1 小时） | 订单与库存各一条 `increase(...{result="failed"}[1h])` | 与删除量成对看：失败在涨、删除为 0 = 持续报错 |
| 幂等表行数 | `athena_order_request_rows`、`athena_stock_deduct_rows` | 每轮采样一次，不是实时 `COUNT(*)`；只增不减通常是幂等键用错 |
| 归档单轮耗时（秒） | `athena_order_request_archive_duration_seconds`、`athena_stock_deduct_archive_duration_seconds` | 失败轮也会写，避免「慢且一直失败」在图上消失 |

单位选择：删除量与失败轮数用 `short`（都是计数），行数用 `short`，耗时用 `s`。刻意不把
「删除行数」和「失败轮数」画在同一张图里——量纲不同会把失败线压成一条贴地的直线。

## 3. 校验

- `verify.sh` 的 `[monitoring]` 会扫面板里的 `athena_*` 指标名（去掉 `_total`/`_seconds` 后缀后）
  与 Java 里的点分常量比对，写错指标名直接失败。
- 用 Grafana 11.6 真实加载 provisioning，`/api/dashboards/uid/athena-runtime` 取回 19 个面板
  （13 个数据面板 + 6 个 row），新面板 `gridPos` 与 `id` 无冲突。
  后续加入「告警回执」一行后是 24 个面板（17 + 7），见 [告警回执看板](alert-receipt-dashboard.md)。

## 4. 已知取舍

- 1 小时增量在 Grafana 上每 30s 刷新都重算一次，窗口内数字会抖动，这是 `increase` 的固有行为，
  看趋势足够，不要拿它当精确账。
- 归档默认关闭时这几块面板是空的——不是故障，`athena.order.request-archive.enabled` /
  `athena.stock.deduct-archive.enabled` 打开后才会有序列。
