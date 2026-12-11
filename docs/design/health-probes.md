# 健康检查与 k8s 探针接线

## 1. 现状与问题

六个 Deployment（eureka、gateway、user、order、stock、point）都已经配了 `readinessProbe` / `livenessProbe`，指向 `/actuator/health/readiness` 与 `/actuator/health/liveness`；`10-config.yaml` 已通过 `MANAGEMENT_ENDPOINT_HEALTH_PROBES_ENABLED=true` 打开探针分组；`athena-common.yml` 已把 `health` 放进 `management.endpoints.web.exposure.include`。

也就是说「端点存在、探针能通」。但通不等于对，四个缺陷会让这套探针在生产里帮倒忙：

1. **readiness 不反映数据库**。Boot 默认的 readiness 组只含 `readinessState`。MySQL 挂了或连接池耗尽时，Pod 依然是 Ready，流量继续打进来，用户拿到一片 500，而 k8s 完全不知道这个实例已经不能干活。
2. **没有优雅停机**。默认 `server.shutdown=immediate`，SIGTERM 一到直接杀进程，在途请求被切断。滚动发布时每一次替换都会丢请求，而这恰恰是探针体系最该解决的场景。
3. **没有 startupProbe**。慢启动只靠 liveness 的 `initialDelaySeconds: 60` 兜。Boot 4 + Eureka 客户端 + Seata 在冷启动或 CPU 被限流的节点上超过 60 秒很常见，一旦超时就被判定为「死了」，重启后更慢，进入重启循环。
4. **探针超时用默认值 1 秒**。JVM 一次 Full GC 停顿就可能让 kubelet 连续失败，把健康实例摘掉或重启。

## 2. 三个探针的分工

| 探针 | 回答的问题 | 失败后 k8s 的动作 | 该放什么 |
| --- | --- | --- | --- |
| `startupProbe` | 进程启动完了吗 | 重启容器 | 只看端口能否响应 |
| `readinessProbe` | 现在能接流量吗 | 从 Service 摘掉，不重启 | `readinessState` + 数据库 |
| `livenessProbe` | 进程是不是卡死了 | 重启容器 | 只放 `livenessState` |

**数据库只进 readiness，绝不进 liveness。** 数据库宕机时重启应用解决不了任何问题，只会让所有实例同时重启、同时重新连库，把一次故障放大成全站雪崩。数据库不可用时正确动作是「摘流量、等人修库」，不是「重启应用」。

同理，readiness 也不加 Eureka 注册状态：注册中心抖动时把业务实例全部摘掉，等于自己制造一次全站不可用。

## 3. 配置

### 共享配置（`athena-common-web` 的 `athena-common.yml`）

四个业务服务都引入这份配置，改一处即生效：

```yaml
server:
  # 收到 SIGTERM 后先停止接新请求，把在途请求处理完再退出
  shutdown: graceful

spring:
  lifecycle:
    # 与 k8s 的 terminationGracePeriodSeconds 配合，必须小于它
    timeout-per-shutdown-phase: 20s

management:
  endpoint:
    health:
      group:
        # 显式声明：liveness 只关心进程自己，加任何外部依赖都会导致「库挂了、应用被重启」
        liveness:
          include: livenessState
        readiness:
          include: readinessState,db
```

显式写 `liveness.include: livenessState` 不是为了改变行为（默认就是这样），是为了挡住后来的人往里面加 `db`：这行配置本身就是一条注释。

### 网关（WebFlux，自己的 `application.yml`）

网关没有 DataSource；限流用的 Redis 在过滤器里是 fail-open（Redis 不可用时放行）。所以网关的 readiness 不能含 `redis`——Redis 抖动时把唯一入口全部摘掉，比放行严重得多：

```yaml
management:
  endpoint:
    health:
      group:
        liveness:
          include: livenessState
        readiness:
          include: readinessState
```

### Eureka Server

同样只含 `readinessState`。它是注册中心，自己对「下游能不能干活」没有判断依据。

## 4. 清单改造

每个 Deployment 的容器加三段探针，参数统一：

| 字段 | 值 | 理由 |
| --- | --- | --- |
| `startupProbe.httpGet.path` | `/actuator/health/liveness` | 启动期只验证端点活着，不验证依赖 |
| `startupProbe.periodSeconds` / `failureThreshold` | `5` / `24` | 最多给 120 秒启动；超时才重启 |
| `startupProbe.timeoutSeconds` | `3` | 与另两段探针一致；早期漏配，默认 1 秒在启动期 CPU 争抢下会误判启动失败，被 `verify.sh` 的结构校验抓出 |
| `readinessProbe.timeoutSeconds` | `3` | 默认 1 秒对 JVM 太紧 |
| `readinessProbe.failureThreshold` | `3` | 连续 3 次（约 30 秒）才摘流量，避免瞬时抖动 |
| `livenessProbe.initialDelaySeconds` | `10` | 启动由 startupProbe 把关，liveness 不需要长延迟 |
| `livenessProbe.timeoutSeconds` / `failureThreshold` | `3` / `3` | 一次 GC 停顿不重启，持续卡死才重启 |
| `terminationGracePeriodSeconds` | `40` | 20 秒停机窗 + 20 秒余量（Eureka 注销、连接释放） |

`terminationGracePeriodSeconds` 必须大于 `timeout-per-shutdown-phase`：反过来配，k8s 会在应用还没处理完在途请求时发 SIGKILL，优雅停机等于没配。

## 5. 停机时序

1. k8s 从 Service 摘掉该 Pod 的 Endpoints，同时向容器发 SIGTERM；
2. Boot 把 readiness 置为 `REFUSING_TRAFFIC`，`/actuator/health/readiness` 返回 503；
3. 停止接收新请求，等待在途请求完成，最长 `timeout-per-shutdown-phase`（20 秒）；
4. Eureka 客户端注销、连接池关闭；
5. 进程退出。若 40 秒内没退完，k8s 发 SIGKILL。

第 1 步到第 2 步之间有几秒不同步（Endpoint 摘除与容器信号并行发生），所以「摘流量」不能只靠 k8s，应用侧的 graceful shutdown 才是兜底。

## 6. 验证

本地（不启 k8s）：

```bash
curl -s localhost:8021/actuator/health/readiness   # {"status":"UP"}
curl -s localhost:8021/actuator/health/liveness    # {"status":"UP"}
curl -s localhost:8021/actuator/health             # 整体健康，含 db
```

停掉 MySQL 后再查 readiness，应在两个探测周期内变为 `DOWN`（HTTP 503），而 liveness 仍为 `UP`。这一对行为就是第 2 节那条原则的可观测证据。

集群内：

```bash
kubectl -n athena get pods                       # READY 列应稳定为 1/1
kubectl -n athena describe pod <pod> | grep -A5 Readiness
kubectl -n athena rollout restart deploy/athena-point
kubectl -n athena rollout status deploy/athena-point
```

## 7. 测试与验收

| 测试类 | 覆盖点 |
| --- | --- |
| `HealthProbeIntegrationTest`（point-service，真实 MySQL + 真实 Tomcat） | `/actuator/health/readiness` 与 `/liveness` 均 200 且 `status=UP`；`server.shutdown` 绑定为 `graceful`；readiness 组包含 `db`、liveness 组不包含 `db` |

后两条直接读 `Environment` 断言，钉住「db 只进 readiness」这条原则——它不是运行时偶然行为，而是配置契约，配置被改坏时必须有用例失败。

验收标准：

1. 四个业务服务、网关、Eureka 的 readiness/liveness 均返回 200。
2. 停库后 readiness 转 DOWN、liveness 保持 UP。
3. Spring 上下文里 `server.shutdown=graceful`，`timeout-per-shutdown-phase=20s`。
4. 全量 `mvn -B -Pexamples,extensions clean install` 通过。

## 8. 不做的事

- **不做 PodDisruptionBudget**：现在每个服务单副本，`minAvailable: 1` 会让节点维护永久卡住；等有副本数再说。
- **不做 HPA**：没有压测数据，按 CPU 扩容只会扩出更多等数据库连接的实例。
- **liveness 不加磁盘/内存检查**：这些指标该进告警，不该触发重启。
- **不做自定义 `/health` 端点**：actuator 的 health 分组已经够用，多一套端点就多一套要维护的语义。
