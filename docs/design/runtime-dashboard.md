# 运行时看板：JVM、HTTP 与连接池

## 1. 为什么做

前面几件把业务侧看全了（拒绝原因、outbox 滞留、对账差异），但服务变慢时看板答不了
「慢在哪」：可能是 GC、线程打满、连接池排队，也可能是某个接口自己 5xx。原先 README 的建议
是「想看 JVM 细节另导 Spring Boot 看板（ID 11378）」，那是给别人用的通用看板，指标名和
我们的 `application` 标签、`job` 变量对不上，还得手工改。

这一件交付一块自己的运行时看板，加一条「用户真受影响」的告警。

## 2. 指标从哪来（先实测，不猜）

用打包好的 `athena-user-service` 起了一个真实实例（本地 MySQL 容器 + `eureka.client.enabled=false`），
curl `/actuator/prometheus` 逐个核对过名字，结论与容易踩的坑：

| 类别 | 实际指标 | 说明 |
| --- | --- | --- |
| 堆 | `jvm_memory_used_bytes{area="heap",id=…}`、`jvm_memory_max_bytes` | Eden/Survivor 的 `max` 是 `-1`，求和前要过滤 `> 0`，否则上限算成负数 |
| GC | `jvm_gc_pause_seconds_sum{action,cause}` | 只有 Timer 的 `_sum/_count/_max`，没有 `_bucket`；占比用 `rate(_sum[5m])` 直接得「秒/秒」 |
| 线程 | `jvm_threads_live_threads` | 由 Boot 的 `JvmMetricsAutoConfiguration` 自动绑定，无需代码 |
| HTTP | `http_server_requests_seconds_{count,sum,max}` | 标签 `application/method/uri/status/outcome/exception`，其中 `uri` 是**路径模板** |
| 连接池 | `hikaricp_connections_{active,idle,min,max,pending,timeout_total,usage_seconds_*,acquire_seconds_*}`，标签 `pool="HikariPool-1"` | Hikari 自己的 Micrometer 集成，比 Boot 4 另绑的 `jdbc_connections_*`（只有 active/idle/min/max、标签叫 `name`）更全，看板统一用 `hikaricp_*` |

两个原本担心、实测确认不用做的东西：

1. **uri 高基数**：原计划写 `ObservationFilter` 把未匹配路径归一，实测不必。Spring Framework 7 的
   `DefaultServerRequestObservationConvention` 只在有 `pathPattern` 时用模板，否则按响应给
   `ROOT`/`REDIRECTION`/`NOT_FOUND`/`UNKNOWN`；网关侧实测随机路径 `/api/does-not-exist/abc123`
   落到 `uri="/**"`，MVC 侧 404 也落到 `/**`。随机扫描路径不会进标签。
2. **P95 需要直方图**：默认只出 `count/sum/max`，`histogram_quantile` 拿不到数。需要打开
   `management.metrics.distribution.percentiles-histogram.http.server.requests=true`，
   实测打开后 `_bucket` 从 0 条变成 69 条序列。代价是每个 `(uri,status,method,outcome)` 组合
   乘以桶数；本项目接口数量有限，可以接受，写在 `athena-common.yml` 里对全部服务生效。

## 3. 看板结构

`deploy/monitoring/grafana/provisioning/dashboards/athena-runtime.json`（uid `athena-runtime`，
folder `athena`，与拒绝看板共用 `job` 变量）：

| 行 | 面板 | 查询要点 |
| --- | --- | --- |
| JVM | 堆内存使用（已用 vs 上限） | `sum by (application) (jvm_memory_used_bytes{area="heap"})`；上限用 `jvm_memory_max_bytes{area="heap"} > 0` 过滤掉 `-1` 的分代 |
| JVM | GC 暂停占比 | `sum by (application) (rate(jvm_gc_pause_seconds_sum[5m]))`，单位 percentunit（秒/秒即占比），>5% 说明 GC 已经在抢 CPU |
| JVM | 堆占用率（stat） | 已用 / 上限，80% 橙、90% 红；只做参考，G1 会自己回收，不配告警 |
| JVM | 线程数（stat） | `jvm_threads_live_threads`，突增通常是下游超时把 Tomcat 线程占满 |
| HTTP | 请求速率（按 outcome） | `sum by (application, outcome) (rate(http_server_requests_seconds_count[5m]))` |
| HTTP | P95 延迟（按 uri） | `histogram_quantile(0.95, sum by (le, application, uri) (rate(..._bucket[5m])))` |
| HTTP | 5xx 比例（stat） | 5xx / 全部，5% 橙、20% 红；分母 `clamp_min(..., 0.001)` 防止低流量除零放大 |
| 连接池 | 连接占用（活动/等待/上限） | `hikaricp_connections_{active,pending,max}`；`pending` 持续 > 0 就是池子在排队 |
| 连接池 | 获取连接耗时（均值） | `rate(acquire_seconds_sum) / rate(acquire_seconds_count)`，正常 < 1ms |
| 连接池 | 获取连接超时（近 5 分钟） | `increase(hikaricp_connections_timeout_total[5m])`，出现即说明池子不够或连接泄漏 |
| 最近发布 | 发布 / 回滚时间线（state timeline） | 冒烟结论 `athena_release_smoke_ok` 当红绿背景，`(time() - athena_release_rollback_timestamp) < bool 600` 当蓝块；看「红了 → 多久被撤 → 有没有再发绿」，见 [发布 / 回滚时间线](release-timeline-panel.md) |

## 4. 告警只留一条

`deploy/monitoring/prometheus/rules/athena-runtime.yml`：

```promql
(
  sum by (application) (rate(http_server_requests_seconds_count{status=~"5.."}[5m]))
  /
  sum by (application) (rate(http_server_requests_seconds_count[5m]))
) > 0.05
and
sum by (application) (rate(http_server_requests_seconds_count[5m])) > 0.2
```

- `for: 5m`，`severity: warning`。
- **流量门槛 0.2 req/s 是必要的**：低流量下 1 个 500 / 3 个请求就是 33%，会天天误报；
  门槛把「没人用时的偶发失败」挡在外面，这类问题看板的 5xx stat 能看见，不需要叫。
- 不给堆/GC/连接池配告警：这些是「变慢的前兆」，不是「已经坏了」。堆高 G1 会自己 GC，
  连接池排队通常已经被 5xx 或延迟反映出来；给前兆配告警只会训练人忽略告警。
- 分母用全部请求（含 4xx）：4xx 也是请求，把 4xx 从分母剔除会让「客户端大量打错参数」时
  5xx 比例被放大。

## 5. 不做

- 不改 uri 标签（框架已归一，自己再加一层只会多一处要维护的规则）。
- 不加 JVM/GC/连接池告警（理由见上）。
- 不做 trace / 日志关联：当前没有 tracing 后端，接 Jaeger 是另一件事。
- 不替换 `athena-rejections` 看板：两块各管一段，业务口径在那边，资源口径在这边。

## 6. 验收

- 面板里出现的每个指标名都在真实 `/actuator/prometheus` 输出里出现过（上面第 2 节的实测）。
- `python3 -m json.tool` 通过；Grafana 11.6 加载 provisioning 后 `/api/dashboards/uid/athena-runtime`
  能取到，面板数与 JSON 一致。
- `promtool check config` 加载 12 个规则文件（14 组规则）；`promtool test rules` 跑 `tests/http-5xx.test.yml`
  四段：全 200 不报、全 500 报、1 次/分钟的 500 不报（流量门槛）、4% 5xx 不报（阈值）。