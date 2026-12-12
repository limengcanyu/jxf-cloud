# 网关路由级超时（per-route `response-timeout`）

## 1. 问题

[网关下游失败响应](gateway-downstream-failure.md) 把全局 `spring.cloud.gateway.server.webflux.httpclient.response-timeout` 定成 10s：下游挂住时 10s 后转 504，不会拖到 TCP 超时。

但 10s 对四条路由一视同仁，两个后果：

- **慢查询占住连接池**。`/stock/**`、`/user/**` 都是单表单行操作，正常情况下几十毫秒；真慢到秒级已经该报警，让它拖满 10s 只是白占一条连接、一个 reactor 线程的等待名额。
- **该快速失败的请求等太久**。前端对库存/登录的预期是「秒回或明确失败」。等 10s 再收到 504，用户早就重复点了三次，反而放大下游压力。

所以需要按路由设置超时：能确定很快的链路收紧，包含慢路径的保持全局值。

## 2. 口径

| 路由 | `metadata.response-timeout` | 理由 |
| --- | --- | --- |
| `stock-service` | 3000 | 扣减/查询都是单表单行，3s 还没回就是故障 |
| `user-service` | 3000 | 登录 = 一次用户查询 + JWT 签名，都是毫秒级 |
| `order-service` | 10000 | `placeOrder` 内含库存 + 积分两次 Feign，还要等 Seata 分支事务 |
| `point-service` | 10000 | `/point/reconcile` 是全表扫描（默认关）、`/point/backfill` 是回填 Job，收紧会误杀 |
| 全局兜底 | `10s` | 没写 metadata 的路由（含以后新增漏配的）退回全局值 |

单位是**毫秒**（不是 `3s` 这种 Duration 字符串）。全局仍保留 10s：per-route 是收紧，不是取消兜底。

## 3. 为什么不用自定义过滤器

Spring Cloud Gateway 5.0.5 的 `NettyRoutingFilter` 已经原生支持按路由覆写：

```java
private Duration getResponseTimeout(Route route) {
    if (route.getMetadata().containsKey("response-timeout")) {
        Long responseTimeout = getLong(route.getMetadata().get("response-timeout"));
        if (responseTimeout != null && responseTimeout >= 0) {
            return Duration.ofMillis(responseTimeout);
        }
        return null;
    }
    return properties.getResponseTimeout();   // 全局兜底
}
```

`getLong` 同时接受 `Number` 和数字字符串，负数视为「不设」。也就是说这件事**只需要配置**，写一个自己改 `HttpClient` 超时的过滤器只会和它抢同一个开关，还要处理「哪个先生效」。

超时后 `NettyRoutingFilter` 抛的是 `ResponseStatusException(504)`，[下游失败过滤器](gateway-downstream-failure.md) 的 `classify` 已经把它归到 `TIMEOUT`，统一响应体不用改。

## 4. 为什么 stock/user 敢降到 3s

- **stock**：`POST /stock/deduct`、`GET /stock/**` 都是单表按主键/唯一键命中，MySQL 上 3s 意味着锁等待或实例已经不行了，这时候 504 比继续等有用。
- **user**：登录只查一次 `user` 表、验一次密码、签一个 JWT，全程内存 + 单次索引查询。

反过来，order 里 `placeOrder` 的耗时是「两次远程调用 + 本地事务 + 发消息」，链路长度不是同一个量级；point 的对账是明确的慢操作。这两条**不能**按查询的直觉收紧——把 10s 写成显式值是为了让后来的人看见「这里是刻意保持 10s」，而不是忘了配。

## 5. 指标：给失败计数加 `route` 标签

原来 `athena.gateway.downstream.failure` 只有 `type` 标签，代码注释里的理由是「路由 id 来自配置、改动频繁，做成标签会留下历史 series，定位下游看 WARN 日志」。

按路由设超时之后这个理由不成立了：**「哪条路由在超时」从「日志里翻」变成了一等问题**，而路由 id 是有限集合（当前 4 个），Churn 极低，多几个 series 对 Prometheus 没有压力。所以改成：

```
athena_gateway_downstream_failure_total{type="timeout", route="stock-service"}
athena_gateway_downstream_failure_total{type="unavailable", route="order-service"}
```

- `route` 取自 `ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR`（`RoutePredicateHandlerMapping` 在进入过滤器链之前写入）；
- 太早失败（路由还没匹配上，比如 predicate 阶段外部依赖出错）时拿不到路由，记 `route="unknown"`——这种条目本身就是配置问题的信号，值得单独告警。

这是一次**有意识推翻旧决定**：旧注释的理由在「只有全局超时」时成立，现在不成立了。注释同步改写，不留两套说法。

## 6. 告警

`deploy/monitoring/prometheus/rules/athena-gateway-route-timeout.yml`：

- `AthenaGatewayRouteTimeouts`：`sum by (route) (increase(athena_gateway_downstream_failure_total{type="timeout"}[10m])) > 5` 持续 10m —— 某条路由 10 分钟内超时超过 5 次，说明该路由的超时值或下游容量需要复核；
- `AthenaGatewayRouteUnknownFailure`：`increase(athena_gateway_downstream_failure_total{route="unknown"}[10m]) > 0` —— 有请求在路由匹配之前就失败了，通常是 discovery/配置问题，不是下游慢。

为什么用「次数阈值」而不是「比例」：网关没有按路由的请求量分母（`http.server.requests` 的 `uri` 标签是模板路径，和路由 id 不是同一维度，硬拼会得到错误的比率）。次数阈值配合 `for: 10m` 足够把「偶发一次」过滤掉。

## 7. 测试

`GatewayRouteTimeoutIntegrationTest`（真实 Netty 网关 + JDK HttpServer 桩）：

- 路由 `fast-api` 带 `metadata.response-timeout=300`、桩睡 800ms → 504，且耗时明显小于 800ms（证明是路由超时先触发，不是桩自己返回）；
- 路由 `default-api` 不带 metadata、全局 `response-timeout=5s`、同一个桩 → 200，证明 per-route 没污染其他路由；
- 两次调用的失败计数分别落在 `route="fast-api"`（timeout）与不增加（`default-api` 成功）上。

`GatewayRouteTimeoutConfigTest`（读 `application.yml`，snakeyaml）：

- 四条路由都写了 `metadata.response-timeout`（漏配会静默退回 10s，正是这个组件要防的）；
- `stock-service`、`user-service` ≤ 3000；`order-service`、`point-service` = 10000；
- 所有值 ≥ 1000（再低就是误杀，真正的毫秒级验证只在测试里做）。

`GatewayDownstreamFailureIntegrationTest` 改造：计数助手从「按 type 精确取一个 Counter」改成「按 type 求和」，否则加了 `route` 标签后会 `MeterNotFoundException`。

## 8. 已知取舍

- **只能按路由设 timeout，不能按路由设 connect-timeout**。SCG 没有这个能力，`connect-timeout` 只有全局值；连不上通常是网络/实例问题，和快慢无关，保持全局即可。
- **同一路由内的快慢端点无法区分**。`point` 既有毫秒级的流水查询，也有分钟级的对账，只能取较宽的值。真要拆，得拆路由（`/point/reconcile/**` 单独一条），目前不值得。
- **超时值改了要重启**。路由表来自配置文件（不是 Nacos 动态路由），这点和现有路由表一致。
- **`route="unknown"` 会混进总量**。查「某路由超时多少」时必须带 `route` 过滤，直接 `sum()` 会把未知路由算进去——这是有意的：总量异常时第一件事就该看有没有 unknown。