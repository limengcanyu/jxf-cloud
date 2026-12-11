# 网关路由表健康检查（athena-gateway）

## 1. 问题

上一件把九个 Deployment 的探针接线补齐，网关的 readiness 只含 `readinessState`——意思是「进程起来了、能接连接了」。但网关的全部价值在路由表：**路由为空时它照样 Ready，然后把每个请求都答成 503**。

三种会让路由表为空、而进程照旧健康的情况：

1. `spring.cloud.gateway.routes` 配置写错前缀——Spring Cloud Gateway 5.0 把属性挪到 `spring.cloud.gateway.server.webflux` 下，写在旧位置不报错、也不生效；
2. 打开 `discovery.locator.enabled` 后当作唯一路由来源，但注册中心还没返回任何服务；
3. 动态路由源（配置中心 / 自定义 `RouteDefinitionRepository`）拉取失败。

这三种在 k8s 上的表现都是「Pod 一直 Ready、Service 一直在转发、用户一直 503」，k8s 层面完全看不出来。

## 2. 判定口径

**只看网关自身状态，不看下游实例。**

readiness 加上一条：`RouteLocator.getRoutes()` 数量大于 0 → `UP`；等于 0 → `DOWN`（readiness 返回 503，Pod 摘流量）。

为什么不去逐个 ping `lb://` 路由的下游实例：那会让**任何一个业务服务挂掉就摘掉整个入口**。网关是唯一入口，摘掉它等于全站不可用，比「某个服务暂时不可用」严重得多。下游可用性本来就该由各自服务的 readiness 和负载均衡重试负责——这和「数据库只进 readiness 不进 liveness」「网关 readiness 不含 Redis」是同一条原则：**探针只判断自己，不替别人背锅**。

为什么不用「路由数 ≥ 期望值」：期望值需要随扩服务同步维护，漏改就变成永久 NotReady；而 `0` 与非 `0` 的分界线没有维护成本，且正好对上三种故障——它们的结果都是零路由。

## 3. 实现

新增 `com.spring.cloud.gateway.health.GatewayRouteHealthIndicator`，实现 `ReactiveHealthIndicator`（网关是 WebFlux 应用，阻塞式 `HealthIndicator` 会在 Netty event loop 上占线程）。

| 项 | 取值 |
| --- | --- |
| Bean 名 | `gatewayRoutesHealthIndicator` |
| 健康贡献者名 | `gatewayRoutes`（`*HealthIndicator` 后缀被裁掉） |
| 开关 | `athena.gateway.health.routes.enabled`，默认 `true` |
| detail | `routeCount`、`routeIds`（最多前 10 个，避免 detail 过长） |
| 超时 | `Mono.timeout(2s)`，超时按 `DOWN` 记，防止 `RouteLocator` 实现异常时探针挂住 |

readiness 分组改为 `include: readinessState,gatewayRoutes`；liveness 保持显式只含 `livenessState`——这条显式声明是防呆护栏：后来人想给 liveness 加东西时，得先改这一行，改的时候会看见这段注释。

`management.endpoint.health.show-details` 保持 `never`：探针只需要状态码。要在线上看路由数，临时改成 `always` 或走 `/actuator/metrics`。

## 4. 删掉的三条演示路由

`config/GatewayFilterConfig.java` 原来用代码硬编码了三条路由：`/service1/**` → `lb://spring-cloud-micro-service1`，另外两条同构。它们指向的服务在本仓库不存在，是模板留下的样例。

保留它们的后果不是「多三条无效路由」这么轻：**只要它们还在，`getRoutes()` 永远不为空，第 2 节的判定就永远返回 UP**，探针等于没接。所以直接删掉这个配置类，路由只保留 yml 里声明的那份（`application-dev.yml`、`application-k8s.yml`）。

顺带清掉 `application-dev.yml` 里「GatewayFilterConfig 中配置 modifyRequestBody 后，这里不用再配置」这行注释，它指向的类已经不存在了。

## 5. 已知取舍

- 路由表非空但全部指向已下线的服务时，网关仍然 Ready——按上面的口径这是有意的：那是下游的问题。
- `getRoutes()` 每次探测都会遍历一次路由表（内存集合，几到几十条），成本可忽略；没有加缓存，避免「缓存里的旧结果让探针说谎」。
- 网关目前在 k8s profile 里只配了 order、user 两条路由，stock、point 没有路由。这是既有缺口，与探针无关，单独处理。

## 6. 验收

```bash
# 单元 7 例 + 集成 3 例（有路由 UP / 空路由 503 且 liveness 仍 200）
./scripts/verify.sh -m athena-gateway

# 应用起来后看状态码（show-details=never 时只有状态码）
curl -s -o /dev/null -w '%{http_code}\n' localhost:8091/actuator/health/readiness
```

集群里可用 `kubectl describe pod` 观察 `Readiness probe failed: HTTP probe failed with statuscode: 503`——把 `athena.gateway.health.routes.enabled=true` 且路由配置清空就能复现。

## 7. 不做的事

- 不在 liveness 里加路由检查（路由表重建不应该导致重启循环）；
- 不检查下游实例数、不做「所有路由的下游都可达」这种依赖式判定；
- 不引入路由数量的阈值配置；
- 不做路由级别的细粒度健康端点（按路由暴露状态会让探针变成调试工具，调试用 `/actuator/gateway/routes`）。