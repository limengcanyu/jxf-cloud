# liveness 与 readiness 看着对称，语义正好相反

`/actuator/health/liveness` 和 `/actuator/health/readiness` 只在末尾差一个词，但它们回答的
是两个完全不同的问题：

- **liveness** 决定「要不要重启这个 Pod」。它只能看进程自身（`livenessState`）；
- **readiness** 决定「要不要把这个 Pod 从 Service endpoints 里摘掉」。有数据库的服务必须
  看 `db`。

把 `db` 放进 liveness，一次数据库抖动会让**所有** Pod 同时被判定为死、同时重启——故障从
「库慢」升级成「整个集群起不来」。反过来，readiness 不看 `db`，库挂了 Pod 仍然 Ready，
网关继续把请求转给一个必然 500 的实例：用户看得到错误，运维看到的是一排绿色的 Pod。

## 1. 现状：同一个仓库里三种做法

| 服务 | readiness 组 | 有库吗 |
| --- | --- | --- |
| user / order / stock / point | `readinessState,db` | 有（继承自 `athena-common.yml`） |
| alert | `readinessState,db` | 有（自己写的） |
| gateway | `readinessState,gatewayRoutes` | 没有；路由表为空才是真的不能接流量 |
| eureka / api-docs / admin | `readinessState` | 没有 |

配置本身都是对的，但**只有 point 有可执行的契约**：
`services/athena-point-service` 的 `HealthProbeIntegrationTest` 会起真实 MySQL、拉起
Spring 上下文，断言两条探针都 200、`readiness` 含 `db`、`liveness` 不含 `db`。

其余 8 个服务的正确性只写在 yml 的注释里。约定不会自己守住——有人为了「排障方便」把 `db`
加进 liveness，或者在整理 `athena-common.yml` 时顺手删掉 `,db`，没有一条测试会红。

## 2. 四条判据

`scripts/check_health_groups.py`（`--root` / `--selftest`）把 point 那份契约静态地覆盖到
9 个服务：

| # | 判据 | 抓的是什么 |
| --- | --- | --- |
| 1 | 有 `spring.datasource.url` 的模块，`readiness.include` 必须含 `db` | 库挂了 Pod 仍 Ready，继续吞请求吐 500 |
| 2 | `liveness.include` 不许含数据存储 / 消息类指示器 | 库抖一下，全线 Pod 同时重启 |
| 3 | 探针路径必须与组名一致（`livenessProbe`/`startupProbe` → `.../liveness`，`readinessProbe` → `.../readiness`） | liveness 探到 readiness 组，等于「依赖未就绪就重启」 |
| 4 | 探针路径是 `/actuator/health/*` 时，`exposure.include` 必须含 `health` | 端点 404，探针永远失败，Pod 起不来 |

判据 2 的外部依赖清单是 `db`、`redis`、`mongo`、`elasticsearch`、`kafka`、`rabbit`、
`cassandra`、`mail`、`liquibase`、`flyway`。**`gatewayRoutes` 不在其中**：网关是唯一入口，
下游全挂时必须自己摘流量，那是第 30 件确认过的设计（它只判断路由表是否为空，不探测下游
实例），不在这里翻案。

判据 4 区分「没写」和「写了但不含 health」：`management.endpoints.web.exposure.include`
不写时 Spring Boot 的默认值就是 `health`，eureka 正是这种情况——不能因为没写就判 404。
这个判断在第一版写错过，一跑就报了 eureka 三条，修完补成了 `--selftest` 的第 8 种情形。

模块配置按「自身 `application.yml` + 它 import 的 `athena-common.yml`」合并后判定，所以
改公共配置会让受影响的四个服务一起报。

## 3. 明确不做

- 不解析 `livenessState` / `readinessState` 之外的自定义 `HealthIndicator` 实现类：那需要
  读 Java 源码、还要判断 bean 是否真的被注册，静态解析一定误报；
- 不校验 `probes.enabled`：group 显式定义后端点就存在，不依赖这个开关；
- 不校验探针的 `periodSeconds` / `failureThreshold` 数值：`check_k8s` 的结构校验已经管
  `timeoutSeconds >= 2`，再叠一层阈值判断只会变成拍脑袋；
- 不删 point 的 `HealthProbeIntegrationTest`：静态门禁证明「配置写对了」，那条测试证明
  「运行时真的生效」，两者不重复。其余 8 个服务要不要各补一份同样的容器测试，是另一个
  取舍（8 个 Testcontainers 上下文的代价 > 收益），单独一件再议。

## 4. 实测

正向：`python3 scripts/check_health_groups.py --root .` → 9 个服务、9 个模块，`OK`。

反向验证四条，各改一处跑完还原：

1. `athena-common.yml` 的 `readiness.include` 去掉 `,db` → `rc=1`，**一次报四条**
   （user / order / stock / point 都继承它）；
2. gateway 的 `liveness.include` 改成 `livenessState,db` → `rc=1`，「所有 Pod 会同时被判定
   为死并一起重启」；
3. 清单的 `readinessProbe` 路径改成 `/actuator/health/liveness` → `rc=1`，「liveness 探到
   readiness 组」；
4. gateway 的 `exposure.include` 去掉 `health` → `rc=1`，**三条**（三条探针各报一条）。

`--selftest` 覆盖八种情形：全对、readiness 漏 db、liveness 含 db、探针指错组、health 未
暴露、无库不强求、从 `athena-common.yml` 继承、exposure 未声明时按默认放行。