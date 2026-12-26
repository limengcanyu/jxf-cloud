# Kubernetes 部署清单

按当前工程结构生成的清单，端口与 `application.yml` 保持一致。历史导出的旧清单在 `docs/Kubernetes/`，只作参考。

## 目录

| 文件 | 内容 |
| --- | --- |
| `00-namespace.yaml` | 命名空间 `athena` |
| `10-config.yaml` | ConfigMap `athena-env`（profile、注册中心、数据库地址）+ Secret `athena-secret`（密码、JWT 密钥） |
| `20-eureka.yaml` | 注册中心，ClusterIP 8761 |
| `30-gateway.yaml` | 网关，NodePort 30091 → 8091 |
| `40-business-services.yaml` | user 8041 / order 8011 / stock 8031 / point 8021 |
| `45-point-backfill.yaml` | 积分批次回填的一次性 Job（ConfigMap 装 SQL），跑完即可删 |
| `50-monitor-services.yaml` | api-docs 8061 / admin 8762 / alert 8085 |

所有服务统一用 `SPRING_PROFILES_ACTIVE=k8s`，注册中心地址由 `EUREKA_CLIENT_SERVICEURL_DEFAULTZONE` 注入，因此换命名空间只需要改 ConfigMap，不用重新打包。

## 先决条件

镜像（Dockerfile 在仓库根目录，任意服务的 `-execute.jar` 都能用）：

```bash
docker build -t athena/athena-gateway:1.0.0-SNAPSHOT \
  --build-arg JAR_FILE=platform/athena-gateway/target/athena-gateway-1.0.0-SNAPSHOT-execute.jar .
```

镜像以 uid `10001` 非 root 运行，日志写入容器内 `/app/logs`（可通过 `LOG_PATH` 覆盖）。

清单本身不包含有状态中间件，按下表准备：

| 依赖 | 用途 | 清单里的默认地址 |
| --- | --- | --- |
| MySQL | `seata_user` / `seata_order` / `seata_stock` / `seata_point` 四个 schema | `athena-mysql:3306` |
| Seata Server | 分布式事务，order/stock/point 需要。客户端走 `file` 注册直连 TC，不查注册中心，所以**集群里不需要 Nacos**；dev 与本清单共用同一套配置，只有地址不同 | `athena-seata:8091`（`service-port`，不是 Web 端口；可用 `SEATA_SERVER_ADDR` 覆盖） |
| Kafka | point / alert 消费 `order.created`，以及可选的消费 lag 采集 | 由 `spring.kafka.bootstrap-servers` 指定 |
| Prometheus + Grafana | 指标看板与告警 | 见 `deploy/monitoring` |

只跑网关 + 用户服务时，MySQL 之外都不需要；`deploy/monitoring` 的 compose 可以直接跑在宿主机。

## 部署顺序

```bash
kubectl apply -f deploy/kubernetes/00-namespace.yaml
kubectl apply -f deploy/kubernetes/10-config.yaml     # 先改 DB_PASSWORD 与 JWT 密钥
kubectl apply -f deploy/kubernetes/20-eureka.yaml
# 库表建好之后先回填批次，再起业务服务：point 的过期任务与对账在清单里是打开的
kubectl apply -f deploy/kubernetes/45-point-backfill.yaml
kubectl -n athena wait --for=condition=complete job/athena-point-backfill --timeout=5m
kubectl apply -f deploy/kubernetes/40-business-services.yaml
kubectl apply -f deploy/kubernetes/50-monitor-services.yaml
kubectl apply -f deploy/kubernetes/30-gateway.yaml
kubectl -n athena get pods -w
```

网关放最后，避免它先起来把还没注册的下游判成不可用。

访问入口：

```bash
kubectl -n athena port-forward svc/athena-gateway 8091:8091
curl -X POST http://localhost:8091/user/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"123456"}'
```

`athena-admin-server` 的账号密码仍是 `application.yml` 里的默认值 `user/password`，正式环境请一并替换。

## 后台任务开关

服务级开关不放进共享的 ConfigMap `athena-env`（那会让网关、用户服务也带上无关配置），而是写在各自 Deployment 的容器 `env` 里。

`athena-point` 默认打开两个：

| 开关 | 作用 | 前置条件 |
| --- | --- | --- |
| `ATHENA_POINT_EXPIRY_ENABLED=true` | 每小时清理到期批次的剩余积分，写 `point-expire:<lotId>` 负流水 | 已跑过 `45-point-backfill.yaml` |
| `ATHENA_POINT_RECONCILE_ENABLED=true` | 每天比对余额与流水、余额与批次合计，只报告不修复 | 同上；不一致会打 ERROR 日志并触发 `AthenaPointBalanceMismatch` |

`athena-stock` 打开一个：

| 开关 | 作用 | 前置条件 |
| --- | --- | --- |
| `ATHENA_STOCK_DEDUCT_ARCHIVE_ENABLED=true` | 每小时删掉 30 天前的库存幂等记录（`stock_deduct`），单轮最多 20 批 × 1000 行 | 无；但保留窗口必须长于扣减最晚可能被重放的间隔，不然迟到的重试会重复扣 |

`ATHENA_RELIABLE_MESSAGE_KAFKA_LAG_ENABLED` 在 `athena-point`、`athena-alert` 的清单里是**注释掉的**：本清单不含 Kafka，没有 broker 时采集只会每分钟刷错误指标并触发 `AthenaConsumerLagCollectFailed`。集群里接了 Kafka 再取消注释。

这些开关有 `PointDeploymentSwitchTest`、`StockDeploymentSwitchTest` 盯着：清单里漏开、或把服务专属开关写进共享 ConfigMap、或默认打开 lag 采集，构建就会失败。

## 探针

`readiness` 与 `liveness` 分别打 `/actuator/health/readiness`、`/actuator/health/liveness`。这两个分组需要 `MANAGEMENT_ENDPOINT_HEALTH_PROBES_ENABLED=true`，已经放进 ConfigMap —— `show-details: never` 不影响探针，只是不返回组件明细。

## 已知限制

- Eureka 单副本（`replicas: 1`）。要多副本需要把 `EUREKA_CLIENT_SERVICEURL_DEFAULTZONE` 配成多个地址，并给 eureka 用 StatefulSet + headless Service，本清单未包含。
- `athena-alert-service` 的镜像带 SkyWalking `server-core`，体积约 70MB，未做裁剪。
