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
| 库存拒绝 | 扣减结果构成：真扣了 / 幂等命中 / 被拒绝 | `athena_stock_deduct_applied_total{applied=…}` 与拒绝总数 |
| 库存拒绝 | 拒绝率（stat） | 拒绝 /（拒绝 + 真扣了），百分比，>20% 黄、>50% 红 |
| 下游与消息 | 网关失败按 type | `sum by (type) (rate(athena_gateway_downstream_failure_total[5m]))` |
| 下游与消息 | outbox 滞留与死信 | `athena_outbox_stale`（按 status）、`athena_outbox_dead` |
| 下游与消息 | 网关失败按 type / outbox 滞留与死信 | 同上，两块各占半宽 |
| outbox 巡检 | 最近一轮耗时（stat） | `max(athena_outbox_patrol_duration_seconds)`，30 秒橙、60 秒红 |
| outbox 巡检 | 近 5 分钟轮数（stat） | `sum(increase(athena_outbox_patrol_runs_total[5m]))`，为 0 变红（停摆） |
| outbox 巡检 | 巡检速率（轮/分） | `sum(rate(athena_outbox_patrol_runs_total[5m])) * 60`，正常≈1/interval |
| outbox 巡检 | 巡检耗时趋势 | `athena_outbox_patrol_duration_seconds`，30 秒虚线阈值 |

巡检这一行是单独拆出来的：上面那行答「消息有没有卡住」，这行答「巡检本身还活着吗」。
停摆时滞留/死信/耗时都会冻在最后一轮的值上，只有轮数会露馅。见
[巡检心跳](outbox-patrol-heartbeat.md)。

## 4. 「扣减生效」用哪个数

一开始没有计数器，只能用 `http_server_requests_seconds_count{uri="/stock/deduct",status="200"}` 近似。
200 覆盖「真扣了」和「幂等命中没动」两种，重复提交多的场景会把拒绝率压低。

后来补了 `athena.stock.deduct.applied{applied="true|false"}`（见 `stock-deduct-applied.md`），
面板的「扣减结果构成」现在是三条互不重叠的线（真扣了 / 幂等命中 / 被拒绝），
拒绝率的分母是「真扣了 + 拒绝」，幂等重放不进分母——它不算有效请求。
`http_server_requests` 只留给人看接口总量，不再当业务口径。

## 5. 运行时看板（另一块）

业务口径在这块看板；资源口径在 **athena 运行时**（`athena-runtime.json`，uid `athena-runtime`）：
JVM 堆与 GC、线程数、HTTP 速率与 P95、5xx 比例、Hikari 连接池。为什么要分开、指标名怎么实测出来的、
为什么只配一条 5xx 告警，见 [运行时看板](runtime-dashboard.md)。

同一份 `job` 变量约定两块看板共用，`prometheus.yml` 改 job 名时两块一起生效。

## 5.1 环境变量

面板用 `job` 变量过滤（`label_values(up, job)`），默认 All。Prometheus 的 job 名与
`prometheus.yml` 的 `job_name` 一致（`order-service`、`stock-service`、`gateway`），
k8s 里如果换了 job 名，改变量即可，不用改面板。

## 6. 验收

- JSON 能被 `python3 -m json.tool` 通过。
- 面板里出现的每个指标名都在代码里存在（脚本对照）。
- 真起一个 Grafana 容器加载这组 provisioning，日志无 `failed to load dashboard`，
  `/api/search` 能查到 `athena-rejections`。
