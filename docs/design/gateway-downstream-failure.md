# 网关下游不可用时的统一响应（athena-gateway）

## 1. 问题

网关是唯一入口，最常遇到的两种故障都不在自己身上：

1. **下游进程不在**：滚动发布、Pod 被杀、端口没起来。Netty 客户端拿到的是一条 `ConnectException`（`io.netty.channel.AbstractChannel$AnnotatedConnectException`），一路冒到 WebFlux 的默认异常处理；
2. **下游在但不应答**：线程池打满、慢 SQL、死锁。请求一直挂着，直到 `response-timeout` 触发 `ReadTimeoutException`。

这两种情况下网关现在的行为是**返回 Spring 默认错误体**：

```json
{"timestamp":"2026-12-12T10:00:00.000+00:00","path":"/order/placeOrder","status":500,"error":"Internal Server Error","requestId":"..."}
```

和全站的 `Result`（`{"code","message","data"}`）两套结构。前端拿到这种响应只能按「HTTP 状态码对了就解析 Result、不对就当网络错误」来写，而这里的 500 又不像业务错误——它是入口自己没能把请求送出去。更糟的是 500 会被上游的监控算成「服务端 Bug」，把真正的原因（某个下游挂了）淹没掉。

## 2. 口径

| 场景 | 状态码 | 响应体 | 指标 `type` |
| --- | --- | --- | --- |
| 连接被拒 / 域名解析失败（`ConnectException`、`UnknownHostException`） | 503 | `code=503`，`下游服务不可用，请稍后重试` | `unavailable` |
| 负载均衡找不到实例（Gateway 的 `NotFoundException`，本身就是 503） | 503 | 同上 | `unavailable` |
| 上游网关/代理返回 502 | 502 | `code=502`，`下游服务返回错误网关` | `unavailable` |
| 响应超时（`ReadTimeoutException`、`java.util.concurrent.TimeoutException`、504） | 504 | `code=504`，`下游服务响应超时，请稍后重试` | `timeout` |
| 下游自己返回 4xx/5xx | 原样透传 | 原样透传 | 不计数 |
| 其它异常（代码 bug、序列化失败） | 不接管 | 交给默认处理器 | 不计数 |

**最后两行是这个组件的边界**：只接管「请求没送达或没等到」的失败。下游返回 400/409/500 是业务结果，网关改写成 503 会让前端分不清「我的参数错了」还是「服务挂了」；而未知异常必须留下原始堆栈，不能被包装成「下游不可用」掩盖真 Bug。

## 3. 实现位置：为什么是全局过滤器而不是 `ErrorWebExceptionHandler`

WebFlux 里接管异常的正规做法是自定义 `ErrorWebExceptionHandler`（`@Order(-2)` 盖掉默认的 `-1`）。这里不用它，原因有二：

- **拿不到「响应是否已提交」的准确时机**。默认处理器是在响应流已经出错后才介入，此时响应头可能已经写出，再改状态码会抛 `IllegalStateException`，反而把原始错误盖掉；
- **范围太大**。它接管的是整个应用的异常，包括 actuator、静态资源、路由断言失败（404）。这些都是正常语义，不该被统一成 503。

全局过滤器用 `Ordered.LOWEST_PRECEDENCE`（`Integer.MAX_VALUE`）挂在最内层，`chain.filter(exchange).onErrorResume(...)` 正好包住路由转发那一段（`NettyRoutingFilter` 的 order 是 `Integer.MAX_VALUE - 1`）；

- 错误只可能来自「转发下游」，不会误伤鉴权（-100）和限流（-90）自己写的 401/429；
- 进入 `onErrorResume` 时先看 `response.isCommitted()`，已提交就原样抛出，绝不二次写响应。

## 4. 流程

```
请求 → AuthGlobalFilter(-100) → GatewayRateLimitFilter(-90) → … → DownstreamFailureFilter(MAX)
                                                                        │
                                                       chain.filter 包住 NettyRoutingFilter
                                                                        │
                                    ┌───────────────────────────────────┴───────────────────┐
                                 正常返回                                              抛异常
                                    │                                                      │
                              原样回给客户端                                    response.isCommitted()?
                                                                         是 ─→ 原样抛出
                                                                         否 ─→ classify(异常链)
                                                                                 ├─ 认不出 ─→ 原样抛出
                                                                                 └─ 认得出 ─→ 503/502/504 + Result + 计数
```

`classify` 沿 `getCause()` 链逐层判断（Netty 异常经常被包两三层），并用 `cause == this` 防自环：

- `ConnectException` / `UnknownHostException` → `unavailable`；
- 类名含 `Timeout`（覆盖 `io.netty.handler.timeout.ReadTimeoutException`，它不继承 `java.util.concurrent.TimeoutException`）或 `java.util.concurrent.TimeoutException` → `timeout`；
- `ResponseStatusException` 且状态码是 502/503/504 → 按状态码归类（Gateway 找不到实例时抛的 `NotFoundException` 就是 503 的 `ResponseStatusException`）。

## 5. 指标与告警

| 指标 | 类型 | 含义 |
| --- | --- | --- |
| `athena.gateway.downstream.failure{type="unavailable"}` | Counter | 连不上 / 找不到实例 / 502 的次数 |
| `athena.gateway.downstream.failure{type="timeout"}` | Counter | 超时的次数 |

不带 `route` 标签：路由 id 来自配置，改动频繁，做成标签会在 Prometheus 里留下一堆历史 series；真要定位是哪个下游，看网关 `WARN` 日志里的 path（`log.warn("下游调用失败，已转成 {}：{} {}")`）。

`deploy/monitoring/prometheus/rules/athena-gateway-downstream.yml`：

- `AthenaGatewayDownstreamUnavailable`：`increase(...{type="unavailable"}[5m]) > 0` 持续 5m —— 连不上通常意味着有个服务整个挂了，5 分钟内还在持续就该叫人；
- `AthenaGatewayDownstreamTimeout`：`increase(...{type="timeout"}[5m]) > 0` 持续 10m —— 偶发超时正常，持续 10 分钟说明下游已经过载，比等到熔断全开更早。

## 6. 不做的事

- **不在网关重试**。网关重试会把一个慢请求变成 N 个，正好压垮已经过载的下游；重试由调用方按幂等键决定（下单接口已经有 `requestNo`）。
- **不在网关做熔断**。熔断在 Feign 客户端侧已经有了（`athena-component-circuitbreaker`），网关再加一层，两层的窗口和阈值要一起调，收益不抵维护成本。
- **不改写 4xx**。401/429 是网关自己写的，404 是路由没匹配上，都属于正常语义。

## 7. 测试

`GatewayDownstreamFailureIntegrationTest`（真实 Netty 网关 + JDK `HttpServer` 桩 + 随机端口）：

- 路由指向一个**已经关闭的端口**（先 `bind(0)` 拿号再关掉）→ 503，`code=503`，message 是「下游服务不可用」；`unavailable` 计数 +1；
- 路由指向**故意慢 1 秒**的桩，`response-timeout=300ms` → 504，`code=504`，message 是「下游服务响应超时」；`timeout` 计数 +1；
- 路由指向**自己返回 500** 的桩 → 500 原样透传，body 是桩自己的内容，两个计数都不动（网关不能把业务 5xx 改写成 503）；
- 未知路径 → 404 原样返回（`ErrorWebExceptionHandler` 没被换掉，正常语义不变）。

## 8. 已知取舍

- **只处理「没送达」**。下游收到请求后自己 500，网关无能为力也不该伪造原因。
- **响应已提交时无能为力**。大文件流式响应传到一半下游断了，客户端拿到的是截断的流；这种情况只能靠客户端校验，网关补不了一个新的状态码。
- **超时值要配**。不放 `response-timeout` 时下游挂住会拖到 TCP 超时（分钟级），网关的线程没被占住但连接和排队会被拖长。当前配置见 `application.yml` 的 `spring.cloud.gateway.server.webflux.httpclient`，按下游 P99 的 3 倍左右设。