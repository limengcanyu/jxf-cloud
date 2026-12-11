# 网关服务路由（point-service / stock-service）

## 1. 问题

k8s profile 只有 `order`、`user` 两条路由，`stock`、`point` 进集群后访问不到；dev profile 同样只有两条。更麻烦的是路由表在两个 profile 里各抄了一份，加服务时漏改哪一份都只在对应环境暴露。

补路由的过程中又发现一个更要紧的问题：**四条路由都带 `StripPrefix=1`，而下游控制器自己就映射在 `/order`、`/point` 上**。`StripPrefix=1` 会剥掉第一段路径，`/point/lot` 到下游变成 `/lot`，直接 404——也就是说这两条「看起来存在」的路由其实一直是坏的。

先用一条真实链路的用例把它照出来：

```
expected: <GET /point/lot?pointCode=U1&limit=5>
 but was: <GET /lot?pointCode=U1&limit=5>
```

## 2. 改法

**① 路由表只留一份。** 从 `application-dev.yml`、`application-k8s.yml` 中删掉 `routes`，统一放进主配置 `application.yml`，两个 profile 只保留注册中心地址等真正有差异的部分（dev 指向 localhost、k8s 指向 `http://athena-eureka:8761/eureka/`）。四条路由的 `lb://` 服务名在两个环境一致，没有需要按环境覆盖的字段。

**② 去掉 `StripPrefix`。** 网关不做路径重写：请求 `/point/lot` 原样转给 point-service，由它自己的 `/point` 映射接住。是否重写属于「网关要不要当统一前缀」的架构选择，本项目选的是「不做」——各服务本来就按自己的名字暴露路径，网关只负责转发与鉴权。

**③ 路由清单：**

| id | uri | 断言 |
| --- | --- | --- |
| `order-service` | `lb://spring-cloud-order-service` | `Path=/order/**` |
| `stock-service` | `lb://spring-cloud-stock-service` | `Path=/stock/**` |
| `point-service` | `lb://spring-cloud-point-service` | `Path=/point/**` |
| `user-service` | `lb://spring-cloud-user-service` | `Path=/user/**` |

`alert-service`、`api-docs`、`eureka`、`admin-server` 刻意不配路由：alert 只消费消息、不对外提供接口，api-docs 由自己的入口访问，注册中心与管理端不该经业务网关暴露。

## 3. 测试

`GatewayServiceRouteIntegrationTest`（3 例）：真实网关 + JDK `HttpServer` 作下游，通过 `spring.cloud.discovery.client.simple.instances` 把 `lb://spring-cloud-point-service` 指到桩端口，断言下游收到的**方法与完整路径（含 query）**——`GET /point/lot?pointCode=U1&limit=5`、`POST /stock/deduct` 原样到达；未配路由的 `/alert/notify` 返回 404 且请求没打到下游。这条用例的作用是：任何一次「加个 StripPrefix 试试」都会在这里变成红色。

`GatewayRouteTableTest`（3 例）：不起 Spring，直接读配置与部署清单。

- 从 `deploy/kubernetes/40-business-services.yaml` 读 Deployment 名（排除 alert、api-docs），逐个断言存在同名前缀的路由，且 uri 是 `lb://spring-cloud-<name>-service`、predicates 恰为 `Path=/<name>/**`、**没有 filters 段**。清单加了服务、路由没加，这里就红。
- `application-dev.yml`、`application-k8s.yml` 里不得再出现路由（防止又抄回去）。
- 路由 id 恰好是四个，不多不少（多出来的往往是废弃路由）。

`GatewayRouteHealthEmptyRoutesIntegrationTest` 原先靠「profile 文件不存在所以路由为空」制造空表；路由搬到主配置后这个前提没了，改为测试资源 `application-empty-routes.yml` 里显式 `routes: []` 覆盖。语义不变：空路由表 → readiness 503、liveness 200。

## 4. 已知取舍

- **不按环境裁剪路由**：dev 环境里 point/stock 的路由指向的服务即使没起，也只是该路径 503；`lb://` 没有实例时 fail fast，不影响其他路由。
- **不做路径级重写**：老系统如果请求的是 `/api/point/...` 这种统一前缀，本项目不支持，需要改调用方或另加一条带 `StripPrefix` 的显式路由（并在 `GatewayRouteTableTest` 里为该路由开白）。
- **路由数会随服务数增长**，配置文件会变长；换来的是「哪些服务对外」在一处可读可审计。真要上千条再考虑配置中心动态路由。

## 5. 验收

```bash
./scripts/verify.sh -m athena-gateway

# 集群内手工验（port-forward 到网关）
kubectl -n athena port-forward svc/athena-gateway 8091:8091
curl -s 'localhost:8091/point/lot?pointCode=U1' -H "token: <jwt>"
```