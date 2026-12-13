# 文档索引

工程当前的状态以根目录 `README.md` 与 `TESTING.md` 为准，本目录其余内容多数是改造前整理的笔记，保留作为背景资料。

## 当前有效

| 位置 | 内容 |
| --- | --- |
| `README.md`（仓库根） | 版本基线、工程结构、依赖约束、配置分层、可观测性、运行前置条件 |
| `TESTING.md`（仓库根） | 测试范式、集成测试、本地联调冒烟、Checkstyle/Spotless |
| `deploy/kubernetes/` | 集群部署清单与说明（当前唯一可用的 k8s 清单） |
| `deploy/monitoring/` | Prometheus + Grafana 的 compose、抓取配置、看板供给 |
| `docs/design/idempotency.md` | 幂等组件设计：KEY 规则、执行时序、失败策略、测试与验收标准 |
| `docs/design/ratelimit.md` | 限流组件设计：令牌桶脚本、维度 KEY、fail-open 取舍、测试与验收标准 |
| `docs/design/circuitbreaker.md` | 熔断降级设计：resilience4j 与 Sentinel 双实现、降级协议、互斥守卫、测试与验收标准 |
| `docs/design/reliable-message.md` | 可靠消息设计：本地消息表、加锁扫描、退避重试、消费去重、测试与验收标准 |
| `docs/sql/user.sql` | 用户表初始化脚本（初始账号 admin/123456） |
| `docs/sql/reliable-message.sql` | 可靠消息建表脚本（本地消息表 + 消费去重表） |
| `docs/sql/alert.sql` | 告警回执建表脚本（告警事件 + 值班确认） |
| `docs/troubleshooting/troubleshooting.md` | 历史问题记录（bootstrap 依赖缺失导致的报错等） |

## 历史笔记

以下目录是改造前的环境搭建与工具笔记，端口、模块路径、配置前缀都可能是旧的，**不要直接照抄命令**：

| 位置 | 说明 |
| --- | --- |
| `docs/Kubernetes/` | 旧版导出的 Deployment/ConfigMap 快照，端口与 profile 已失效 |
| `docs/Prometheus/` | 旧的手写抓取配置，已被 `deploy/monitoring/prometheus/prometheus.yml` 取代 |
| `docs/Docker/` | 旧 Dockerfile（JDK 17）与手工 `docker run` 示例，现用仓库根 `Dockerfile` |
| `docs/SkyWalking/`、`docs/Arthas/`、`docs/JMeter/` | 工具接入笔记，与代码结构无关 |
| `docs/Nacos/`、`docs/Seata/`、`docs/Sentinel/`、`docs/ZooKeeper/` | 中间件搭建笔记 |

## 已知过期内容

- 旧笔记里的端口：order 8082、user 8083、服务统一 8080，当前分别是 8011、8041，网关 8091。
- 旧笔记里的网关前缀 `spring.cloud.gateway.routes`，当前为 `spring.cloud.gateway.server.webflux.routes`。
- 旧笔记里的 `spring.profiles.active=common`，当前共享配置改为 `spring.config.import: classpath:athena-common.yml`。