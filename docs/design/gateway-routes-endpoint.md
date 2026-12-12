# 网关路由诊断端点（`/actuator/gateway-routes`）

## 1. 问题

[路由表健康检查](health-probes.md) 只回答一个问题：路由表非空吗。排查「某条路由一直 504」时真正要看的两个数是：

- **这条路由实际生效的超时是多少**（是 `metadata.response-timeout` 覆盖了全局，还是退回全局）；
- **这条路由背后有几个实例**（`lb://` 服务在注册中心里还剩几个）。

现在这两个信息分别在 `application.yml` 和 Eureka 控制台，排障要来回切。路由级超时落地之后（见 [路由级超时](gateway-route-timeout.md)），"这条路由的超时值"从隐式变成显式配置，更需要一个地方能直接看到"实际生效值"。

## 2. 口径

| 决定 | 值 |
| --- | --- |
| 端点 id | `gateway-routes`，即 `/actuator/gateway-routes` |
| 装配开关 | `athena.gateway.routes-endpoint.enabled`，**默认 true** |
| Web 暴露 | **不写进** `management.endpoints.web.exposure.include`，运维按需加 |
| 操作类型 | 只读，无写操作；不触发路由重建 |
| 实例数来源 | `ReactiveDiscoveryClient`（Eureka 客户端），只读 |
| 查询超时 | 实例数查询 2s 超时，超时与异常都降级成字段，不让端点变慢或 500 |

**为什么不默认暴露**：这个端点会列出内网服务名、实例数和超时配置，属于拓扑信息。网关的 `/actuator/**` 在鉴权白名单里（本地开发和探针需要），默认暴露等于把拓扑开在公网入口上。要开就显式在 `management.endpoints.web.exposure.include` 里加 `gateway-routes`，并且只在内网端口或运维网段访问。

**为什么不塞进 health**：health 是给 kubelet 判生死的，`show-details` 现在是 `never`；把拓扑塞进去要么被迫打开 detail、要么运维根本看不到。诊断信息不该改变 readiness 语义——路由表非空就 UP，这事已经定了。

## 3. 响应

```json
{
  "globalTimeoutMillis": 10000,
  "routes": [
    {"id": "order-service", "uri": "lb://spring-cloud-order-service", "order": 0,
     "timeoutMillis": 10000, "timeoutSource": "metadata",
     "serviceId": "spring-cloud-order-service", "instanceCount": 2, "instanceError": null},
    {"id": "stock-service", "uri": "lb://spring-cloud-stock-service", "order": 0,
     "timeoutMillis": 3000, "timeoutSource": "metadata",
     "serviceId": "spring-cloud-stock-service", "instanceCount": 0, "instanceError": null},
    {"id": "legacy-report", "uri": "http://report.internal:8080", "order": 0,
     "timeoutMillis": 10000, "timeoutSource": "global",
     "serviceId": null, "instanceCount": null, "instanceError": null}
  ]
}
```

| 字段 | 含义 |
| --- | --- |
| `globalTimeoutMillis` | 全局 `httpclient.response-timeout`，没配为 `null` |
| `timeoutMillis` | 该路由实际生效的超时；`null` 表示不设超时 |
| `timeoutSource` | `metadata` / `global` / `none` |
| `serviceId` | `lb://` 路由的服务名；非 `lb` 路由为 `null` |
| `instanceCount` | 注册中心里的实例数；非 `lb` 路由或查不到为 `null` |
| `instanceError` | 查实例数失败的原因；成功时为 `null` |

## 4. 超时解析必须和转发时一致

端点报的必须是 `NettyRoutingFilter` 真正会用的值，否则这个端点就是"另一个真实"。规则照抄：

1. `metadata` 里有 `response-timeout` 键 → 取值（`Number` 或数字字符串）；**值 ≥ 0 用它；负数或解析不了视为「不设超时」**，不回退全局；
2. 没有这个键 → 用全局 `httpclient.response-timeout`；
3. 全局也没配 → `null`（不设超时，Netty 用默认）。

第 1 步的「负数 = 不设超时」容易被误读成「回退全局」，端点的 `timeoutSource=none` 就是用来把这个区别摆出来的。

## 5. 实例数为什么不阻塞

`ReactiveDiscoveryClient.getInstances` 在 Eureka 下是读本地缓存，正常是毫秒级；但注册中心抖动时可能挂住。所以：

- 整段用 `Mono` 组合，超时 2s；
- 超时或异常 → `instanceCount=null` + `instanceError=<异常类>: <message>`，**不让端点 500**；
- 非 `lb://` 路由（如直连 `http://`）不查，`serviceId` 与 `instanceCount` 都是 `null`。

**实例数是注册中心里的实例数，不是健康实例数**。Eureka 里可能还有刚下线还没被剔除的实例。要做"健康实例数"必须逐个打下游 probe，那是下个数量级的复杂度，且会把 actuator 变成探测器——不做。

## 6. 装配

```java
@Configuration
@ConditionalOnProperty(prefix = "athena.gateway.routes-endpoint", name = "enabled",
        matchIfMissing = true)
class GatewayRoutesEndpointConfig {
    @Bean
    @ConditionalOnMissingBean
    GatewayRoutesEndpoint gatewayRoutesEndpoint(RouteLocator routeLocator,
                                                ObjectProvider<ReactiveDiscoveryClient> discoveryClient,
                                                HttpClientProperties httpClientProperties) { ... }
}
```

- `RouteLocator` 注入的是网关的 `cachedCompositeRouteLocator`（与健康检查同一个），看到的就是生效路由表；
- `ReactiveDiscoveryClient` 用 `ObjectProvider`：没引注册中心（例如单机跑网关做压测）时端点照样能出超时信息，只是 `instanceCount=null`；
- `HttpClientProperties` 是网关自动装配注册的 bean，直接注入即可，不用自己再绑一遍 `@ConfigurationProperties`。

## 7. 测试

`GatewayRoutesEndpointTest`（纯单元，手工构造 `Route` 与 fake `ReactiveDiscoveryClient`）：

- `metadata.response-timeout=300` → `timeoutMillis=300`、`timeoutSource=metadata`；
- 无 metadata、全局 10s → `timeoutMillis=10000`、`timeoutSource=global`；
- metadata 为 `-1` → `timeoutMillis=null`、`timeoutSource=none`（不回退全局）；
- 非 `lb://` 路由 → `serviceId`、`instanceCount` 都是 `null`，且不去碰 discovery client；
- discovery 返回 2 个实例 → `instanceCount=2`；
- discovery 抛异常 → `instanceCount=null`、`instanceError` 有内容且不抛出；
- 容器里没有 `ReactiveDiscoveryClient` → `instanceError` 说明"没有注册中心客户端"，超时字段照常；
- `athena.gateway.routes-endpoint.enabled=false` 时不装配（`ApplicationContextRunner`）。

`GatewayRoutesEndpointHttpTest`（真实 Netty 网关）：

- 在 `management.endpoints.web.exposure.include` 里加上 `gateway-routes` 后，`GET /actuator/gateway-routes` 返回 200，JSON 里能看到路由 id、`timeoutSource=metadata` 与 `timeoutMillis`；
- 响应里不出现 `payload`、不含下游地址之外的敏感信息（这条靠字段白名单保证，不加通配）。

## 8. 已知取舍

- **不显示路由的 predicate/filter 链**。那是 `RouteDefinition` 的完整 dump，信息量大且和"为什么 504"无关；真要看去 `/actuator/gateway/routes`（SCG 自带，默认关）。
- **实例数不含健康状态**，理由见第 5 节。
- **每次调用都重新查一遍路由表与实例数**，不缓存：这是诊断端点，不是被高频抓取的指标，缓存反而让人怀疑"看到的是不是旧的"。
- **超时值改了要重启**（路由表来自配置文件），端点在重启前一直报旧值——这正确，因为它报的就是当前生效值。
