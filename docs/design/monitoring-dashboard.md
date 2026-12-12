# 监控面板：拒绝与失败

## 1. 为什么做

指标已经攒了二十多个，但 `deploy/monitoring` 里只有告警规则，没有面板。第一次跑起来的人
打开 Grafana 是空的，得自己回忆指标名、写 PromQL。面板的价值不是「好看」，而是把
**两组最容易混的口径**用图钉死：

1. 下单侧 `stock-insufficient` 与库存侧 `insufficient` 是同一件事的两端。两条曲线应该同形；
   不同形就说明中间有请求没到（网关 503/504、熔断降级）。
2. 库存侧的「拒绝」与「200 响应」要能一起看：`applied=false`（幂等命中）也是 200，
   所以 200 不是「扣减成功」的同义词，面板标签必须写清楚。

## 2. 交付形态

纯配置，不动 Java：

- `deploy/monitoring/grafana/provisioning/dashboards/athena-rejections.json`
- 数据源加固定 `uid: prometheus`（避免面板靠「默认数据源」碰运气）
- `provider.yml` 的注释改成「本目录（含子目录）递归加载」

Grafana 11.6 的 file provider 每 30 秒扫一次目录，改 JSON 无需重启。

## 3. 面板结构

| 行 | 面板 | 查询要点 |
| --- | --- | --- |
| 下单拒绝 | 各 reason 拒绝速率（堆叠） | `sum by (reason) (rate(athena_order_request_rejected_total[5m]))` |
| 下单拒绝 | 区间内构成（饼图） | `sum by (reason) (increase(...[$__range]))` |
| 库存拒绝 | 各 reason 拒绝速率（堆叠） | `sum by (reason) (rate(athena_stock_deduct_rejected_total[5m]))` |
| 库存拒绝 | 扣减结果构成：200 vs 被拒绝 | 200 用 `http_server_requests_seconds_count{uri="/stock/deduct",status="200"}` |
| 库存拒绝 | 拒绝率（stat） | 拒绝 /（拒绝 + 200），百分比，>20% 黄、>50% 红 |
| 下游与消息 | 网关失败按 type | `sum by (type) (rate(athena_gateway_downstream_failure_total[5m]))` |
| 下游与消息 | outbox 滞留与死信 | `athena_outbox_stale`（按 status）、`athena_outbox_dead` |
| 下游与消息 | 巡检耗时 | `athena_outbox_patrol_duration_seconds`，30 秒阈值线 |

## 4. 为什么用 `http_server_requests` 近似「扣减生效」

现在没有 `stock.deduct.applied` 计数器。加一个要改 Java，而这一件只做配置。
`POST /stock/deduct` 的 200 响应恰好覆盖「真扣了」与「幂等命中没动」两种，
所以面板标签写「200（生效或幂等命中）」，分母也这么算——拒绝率的语义是
「有多少请求被挡回去」，不含幂等重放，与指标本身的口径一致。

如果以后要区分生效与幂等，加 `athena.stock.deduct.applied{applied=true|false}` 即可，面板换一行查询。

## 5. 环境变量

面板用 `job` 变量过滤（`label_values(up, job)`），默认 All。Prometheus 的 job 名与
`prometheus.yml` 的 `job_name` 一致（`order-service`、`stock-service`、`gateway`），
k8s 里如果换了 job 名，改变量即可，不用改面板。

## 6. 验收

- JSON 能被 `python3 -m json.tool` 通过。
- 面板里出现的每个指标名都在代码里存在（脚本对照）。
- 真起一个 Grafana 容器加载这组 provisioning，日志无 `failed to load dashboard`，
  `/api/search` 能查到 `athena-rejections`。