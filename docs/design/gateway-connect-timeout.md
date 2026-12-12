# 网关路由级连接超时

## 1. 问题

`spring.cloud.gateway.server.webflux.httpclient.response-timeout` 支持按路由用
`metadata.response-timeout` 覆盖，但**连接超时只有全局**：`HttpClientProperties.connectTimeout` 一个值。
没配的时候走 Reactor Netty 默认 30 秒。

于是出现了最难解释的一种慢：库存路由明明写了 3 秒响应超时，某台实例网络半瘫（SYN 有去无回）时，
网关要等满 30 秒才报错——比它自己声明的超时还长 10 倍。响应超时管的是「连上之后等响应」，
管不了「连不上」。

## 2. 机制

`NettyRoutingFilter` 的 `getHttpClient(Route, ServerWebExchange)` 是 `protected`，
`filter()` 通过它取本次请求要用的 `HttpClient`。子类覆写这一个方法就能按路由换客户端：

```java
HttpClient delegate = super.getHttpClient(route, exchange);       // 带全局 connect timeout 的那个
return delegate.option(ChannelOption.CONNECT_TIMEOUT_MILLIS, m);  // 复制一份，改连接超时
```

`Transport#option` 内部先 `duplicate()` 再写配置（看字节码确认过），所以：

- **不会改到共享的那个 client**（否则一条路由的设置会污染全部）；
- 复制时 `ConnectionProvider` 按引用拷贝，**连接池还是同一个**，不会凭空多出一个池。

同一个超时值只建一次客户端，按毫秒数缓存在 `ConcurrentHashMap` 里。

## 3. 优先级

与 `response-timeout` 同一套规则，避免两套口径：

| 情况 | 生效值 | `connectTimeoutSource` |
| --- | --- | --- |
| `metadata.connect-timeout = 1200` | 1200ms | `metadata` |
| `metadata.connect-timeout` 为负数或非法值 | 不设超时（`CONNECT_TIMEOUT_MILLIS=0`） | `metadata` |
| 没有这个 metadata，全局配了 `connect-timeout` | 全局值 | `global` |
| 两处都没有 | Reactor Netty 默认 30s（端点报 `null`） | `none` |

负值不回退全局，和 `NettyRoutingFilter#getResponseTimeout` 一致：写了负数就是明确要求「别管我」。

## 4. 装配

**最初的设计判断是错的，这里记下来。** 原以为 SCG 的
`GatewayAutoConfiguration.NettyConfiguration#routingFilter` 带
`@ConditionalOnMissingBean(NettyRoutingFilter.class)`，声明一个同类型 bean 就能顶掉它。
实测：`javap -v` 显示这个方法只有 `@Bean` 与 `@ConditionalOnEnabledGlobalFilter`，
**没有任何「已存在就别建」的条件**。后果是自定义 bean 和它并存：

- 同名（都叫 `routingFilter`）时，网关开着 `allow-bean-definition-overriding`，
  自动配置在用户配置之后处理，**后者的定义覆盖前者**——自定义实现根本没生效；
- 不同名则两个 filter 都会进 GlobalFilter 链，请求被代理两次。

所以 `GatewayConnectTimeoutConfig` 分两步：`ScgRoutingFilterDefinitionRemover`（BFPP）删掉
「工厂方法是 `routingFilter` 且工厂类是 `GatewayAutoConfiguration$NettyConfiguration`」的那条定义，
再以 `perRouteConnectTimeoutRoutingFilter` 为名声明自己的实现。删的条件卡得很死：
版本升级换了包名就不删（宁可两个 filter 报警，也不误删别人的 bean）。

子类只覆写 `getHttpClient`，`filter()` 的其余逻辑（header 过滤、websocket、响应写回）全部沿用父类。

## 5. 配置

- 全局 `httpclient.connect-timeout: 3000`：TCP 握手超过 3 秒基本可以判定不可用，没必要拖满 30 秒。
- 每条路由显式写 `metadata.connect-timeout`：
  `stock-service` / `user-service` 1000ms（同机房、单表单行，握手 1 秒是宽松值）；
  `order-service` / `point-service` 2000ms（链路长一点，留余量）。

`GatewayRouteTimeoutConfigTest` 加断言：四条路由都必须显式写连接超时，且全局值不能删。

## 6. 诊断

`/actuator/gateway-routes` 每条路由多两列：`connectTimeoutMillis` + `connectTimeoutSource`；
顶层多 `globalConnectTimeoutMillis`。和响应超时并排看，才能回答「这次慢是连不上还是连上了不回」。

## 7. 验收

- 单测：`RouteConnectTimeoutTest` 覆盖上面四种优先级；`PerRouteConnectTimeoutRoutingFilterTest`
  用真实 `HttpClient` 断言「不同超时值给出不同 client、同值复用同一实例、连接池是同一个、
  父类 client 的配置没被改动」。
- 装配测：`GatewayConnectTimeoutWiringTest` 起 Spring 上下文，断言容器里的 `NettyRoutingFilter`
  就是本子类、只有一个，且 `routingFilter` 这个 bean 名已不存在（SCG 定义确实被删）。
- 转发回归：既有的 `GatewayRoutingIntegrationTest` / `GatewayServiceRouteIntegrationTest`
  在新 filter 生效的情况下必须照常通过——它们一旦变红，说明替换把转发搞坏了。
- 配置守护：四条路由的连接超时都存在且 ≤ 全局值。
- 有效性实测：把 `clientFor` 改成直接在 `delegate` 上 `option`（即污染共享实例）时，
  「共享实例的配置不能被改」那条会红；把 BFPP 去掉时，装配测会拿到 SCG 的原始实现而变红。

## 8. 不做的

- 不做「按实例」的连接超时（`lb://` 选实例发生在 `ReactiveLoadBalancerClientFilter`，
  比 `NettyRoutingFilter` 早，但 `HttpClient` 是按请求取的，理论上可按实例缓存——没有实际诉求，先不做）。
- 不动响应超时逻辑。
- 不给连接超时加告警：它表现为 503/504，已被 `athena-gateway-downstream.yml` 覆盖。
