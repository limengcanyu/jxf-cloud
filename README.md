# athena-cloud

![build](https://github.com/limengcanyu/jxf-cloud/actions/workflows/maven.yml/badge.svg?branch=2025.1.x)

## 版本基线

| 组件 | 版本 |
| --- | --- |
| JDK | 25 |
| Spring Boot | 4.0.10 |
| Spring Cloud | 2025.1.5 |
| Spring Cloud Alibaba | 2025.1.0.0 |
| MyBatis-Plus | 3.5.19 |
| Springdoc OpenAPI | 3.0.3 |

依赖版本统一在 `athena-bom` 中管理，业务模块不要重复声明版本号。所有模块 `groupId` 统一为 `org.athena`，以 `artifactId` 区分。

## 工程结构

模块按职责分四层存放，依赖方向只能自上而下：`common` ← `components` ← `services`。

```
athena-bom/                  版本基线，dependencyManagement 的唯一来源
athena-service-parent/       业务服务构建基线：聚合 common 与 components，不算库层
common/                      公共模块：不含业务逻辑，不封装中间件
  athena-common-core         常量、Result、异常、POI/UUID、ThreadContext
  athena-common-web          Servlet 公共 Web 能力：全局异常、拦截器、过滤器、线程池
                             另含共享配置 athena-common.yml
  athena-common-security     JWT 签发与验签，Servlet 与 Reactive 通用
components/                  组件模块：一个中间件一个 jar，引入即生效
  athena-component-monitoring  actuator + Prometheus 指标端点
  athena-component-mybatis-plus / -seata / -registry-client
  athena-component-idempotent  @Idempotent 接口幂等：参数去重 / 一次性令牌，依赖 Redis
  athena-component-ratelimit   @RateLimit 接口限流：Redis Lua 令牌桶，多实例共享额度
  athena-component-circuitbreaker 熔断降级（resilience4j）：默认策略 + 统一 Result 降级
  athena-component-reliable-message 可靠消息：本地消息表 + 定时投递 + 消费去重，不绑定具体 MQ
  athena-component-reliable-message-kafka 可靠消息 × Kafka 桥接：发送阻塞等 ack，消费按消息头去重
extensions/                  按需组件：没有服务依赖；带测试的两个已进默认构建
  athena-component-redis     缓存封装（默认构建，有测试）
  athena-component-circuitbreaker-sentinel 熔断降级（Sentinel）：静态规则注册，与上者互斥（默认构建，有测试）
  athena-component-kafka / -rabbitmq / -rocketmq  仅编译，需 -Pextensions
  athena-component-mongodb / -elasticsearch       仅编译，需 -Pextensions
platform/                    平台组件：对外只暴露一个入口
  athena-gateway             网关：路由 + 鉴权 + 用户/IP 维度限流
  athena-eureka-server       注册中心
  athena-api-docs            Springdoc 文档聚合，http://localhost:8061/doc.html
services/                    业务服务
  athena-user-service / -order-service / -stock-service / -point-service
monitor/                     监控与告警
  athena-admin-server        Spring Boot Admin
  athena-alert-service       接收 Grafana 告警 webhook；消费 order.created 打通知日志
examples/                    示例工程，默认不参与构建，需 -Pexamples 启用
deploy/monitoring/           可观测性栈（Prometheus + Alertmanager + Grafana 的 compose）
deploy/kubernetes/           集群部署清单（按当前端口与 profile 生成）
Dockerfile                   通用运行时镜像，任意服务的 -execute.jar 都能用
```

依赖约束：

- `common` 不依赖 `components`，`components` 不依赖 `services`，反向依赖一律不允许。
- `athena-service-parent` 只做聚合与打包约定，放在根目录，避免公共层去依赖组件层。
- 自有模块（common 与 components）的版本统一由 `athena-bom` 管理，子模块引用时不写 `<version>`。
- 服务之间禁止在 pom 里互相依赖，跨服务调用走 OpenFeign 接口（如 order → stock/point）。
- `platform` 与 `monitor` 可以依赖 `common`，但不能被 `services` 依赖。
- 仓库里不放别人的源码：`.java` 文件头出现 `Copyright` / `SPDX-FileCopyrightText` / `Licensed under the Apache License` 会被 `python3 scripts/check_vendored_code.py` 拦下——本仓库自己的源码不带 license header（`OrderServiceImpl` 第一行就是 `package`），所以任何版权声明都是外来的。要参考第三方库的用法去它官方仓库看跟当前版本对齐的那份；确需内嵌的写 `vendored-code-ok: 原因` 豁免（见 [仓库里躺着 49 个别人的文件，包名还是我们的](docs/design/vendored-code.md)）。
- CI 里 `uses:` 的版本必须与 `scripts/ci-actions.txt` 一致：`python3 scripts/check_ci_actions.py` 会拦下「用了没登记的 action」「yml 写 v4、清单写 v7」「`@main` 这类不可复现的 ref」「清单里有条目但没有任何 workflow 用它」「核对日期超过一年」。升级 action 时两处一起改，顺手把那份清单里的核对日期改成当天。

组件怎么用、配置怎么写、测试覆盖到哪，见 `docs/design/README.md`（组件索引）与各篇设计文档。`scripts/drill.sh` 按手册把四段写操作 + 告警链路端到端演练一遍——「归档失败→修表→手动触发」「库存归档触发」「积分过期触发」「outbox 死信重投」「告警回执落库与确认」「告警通知里的手册链接」「告警通知全链（对端拒收→入队→重投/死信→replay→清理只删 DEAD→事件留存只删已恢复）」「发布静默」「发布报告、发布单生成与发布单路径回查（含历史）」，共 126 条断言，断言只看数据库、端点、Kafka 里的消息与 webhook 收到的通知正文（不看日志文本），改完运维相关代码建议跑一次。半夜收到告警先看 `docs/runbook.md`：按 44 条告警名分节，每条给「含义 / 第一眼看哪个面板或端点 / 常见原因与处置 / 要不要停机」，末尾有端点速查表和「明确不要做的事」。每条告警规则都带 `annotations.runbook_url`，指向手册里该告警的小节锚点（`#alert-<小写告警名>`），Alertmanager 的通知模板把链接写进正文，收到告警直接点进处置步骤（见 [告警与手册的链接](docs/design/alerting-runbook-link.md)）。告警必须有人接：Alertmanager 每次通知都落到 alert-service 的 `alert_event` 表（`docs/sql/alert.sql`），`GET /alert/pending` 看哪些还没人确认、`POST /alert/ack` 认领，15 分钟没人接由 `AthenaAlertUnacknowledged` 再报一次（见 [告警回执](docs/design/alert-receipt.md)）。发布前用 `scripts/silence.sh start <application> --for 30m` 把该服务的告警静默掉（默认 30 分钟、最长 4 小时、只删自己建的；`start` 幂等——已有覆盖到这次的静默就复用，重跑不会叠出第二条，`list` 标 `[本脚本]`/`[手工]`、`status <application>` 给脚本判断，撤完自己的还挂着手工静默时 `release.sh` 只提示不替人撤，见 [静默去重](docs/design/silence-idempotent.md)），发布完 `stop`，否则滚动重启那两分钟会把真告警一起淹掉（见 [发布静默](docs/design/release-silence.md)）。重启完跑 `./scripts/smoke.sh --order <订单地址> --stock <库存地址> --prometheus <Prom 地址>` 给这次发布留一份过/不过的记录（回滚后只要查健康与 5xx 时用 `--rollback-check --order <地址>`）：验下单、同一 `requestNo` 重发拿到原订单、库存侧确认已扣（`applied=false`）、近 10 分钟无新增 5xx；没有完整环境时 `--self-check` 用本地桩验证脚本自身（见 [发布后冒烟](docs/design/release-smoke.md)）。四步可以合成一条命令：`./scripts/release.sh --application order-service --order <地址> [--stock <地址>] [--prometheus <地址>] [--alert-url http://127.0.0.1:8085]`，顺序固定为「确认没有别的发布在滚 → 建静默 → 滚动重启 → 等 rollout → 冒烟 → 上传报告 → 撤静默」（在滚时直接拒绝、连静默都不建，`--force` 才覆盖，见 [并发发布互斥](docs/design/release-concurrency-guard.md)）；冒烟失败保留静默并打印 `rollout undo`（报告照样上传），`--dry-run` 只打印计划（也不写发布单）；带 `--ticket logs/release-order-service.md` 则在结束时（失败也写）落一份发布单：结论、版本（镜像 + revision，滚动前后各读一次，写清「镜像已切换 a → b」还是「同一镜像重启」，读不到写「未知」，见 [版本对比](docs/design/release-version-diff.md)）、每步耗时、报告路径、上传回执与失败时的回滚命令，直接贴进发布单/群；冒烟结果默认写成 `logs/release-<application>-<时间>.json`（请求号、订单号、逐条断言，失败也写），见 [发布编排](docs/design/release-orchestration.md) 与 [冒烟报告](docs/design/smoke-report.md)。配了 `--alert-url` 时这份报告会 POST 给 alert-service 落进 `release_record` 表，`GET /release/last[?application=]` 能取回最近一次发布（结论、断言计数、报告原文、发布单路径），`GET /release/history[?application=&limit=&kind=&sinceHours=]` 往回翻最近几次（默认 10、上限 50，用来判断「是不是连着几次都红」，每条摘要也带发布单路径；`kind=rollback` 只看回滚单，`sinceHours=N` 只看最近 N 小时，`image=<tag>` 只看这个镜像发过几次，见 [发布记录的过滤](docs/design/release-history-filter.md) 与 [按镜像翻记录](docs/design/release-history-image-filter.md)），`GET /release/stats[?application=&days=]` 给窗口内的发布/失败/回滚/同镜像重启次数与成功率（默认 7 天、上限 30，见 [发布统计](docs/design/release-stats.md) 与 [同镜像重启计数](docs/design/release-stats-reboots.md)），另有 `rollbackSamples`/`avgRollbackAfterMinutes`/`maxRollbackAfterMinutes` 说明「撤掉的那版活了多久」（见 [回滚存活统计](docs/design/release-rollback-age-stats.md)）、`GET /release/versions[?application=&days=]` 按镜像聚合出「每个 tag 发过几次、过没过、活了多久」（见 [发布版本台账](docs/design/release-version-ledger.md)），history 每行的 `id`（或冒烟输出里的 `requestNo`，两者二选一）配 `GET /release/record` 能取回这一条的整份报告原文（`failed=2` 时看红的是哪两条，见 [单条发布记录详情](docs/design/release-record-detail.md)；详情末尾的 `rolledBackBy` 直接告诉你「这份后来被哪张回滚单滚掉了、滚回哪个版本」（没被回滚或中间又发过一版就是 null，见 [回滚关联](docs/design/release-record-rollback-link.md)），回滚单详情上的 `rolledBackFrom` 则给出「撤的是哪一版」（`id`/`imageTag`/`revision`/`finishedAt`，见 [回滚单的版本来源](docs/design/release-rollback-source.md)）；上报回执里也带 `id`，`release.sh` 上传完直接把这条精确地址打进发布单，见 [报告原文的地址](docs/design/release-report-pointer.md)；报告体里的 `requestNo`/`orderId` 按列宽卡死 128/64，超长或夹换行直接 400 不落库，见 [报告字段上限](docs/design/release-report-field-limits.md)），`GET /release/retention[?olderThanDays=]` 看表攒了多少、`POST /release/retention/cleanup[?olderThanDays=&confirm=true]` 预演/清理超期记录（默认只预演、下限 30 天、每个服务留最新一条，见 [发布记录留存](docs/design/release-retention.md)），面板一行「最近发布」显示结论与「多久以前」，冒烟红了 10 分钟没恢复由 `AthenaReleaseSmokeFailed` 报出来，红了 30 分钟还没新发布（静默已到期）由 `AthenaReleaseRollbackOverdue` 再叫一次（见 [发布回滚超时](docs/design/release-rollback-overdue.md)）；真要回滚用 `./scripts/release.sh --application order-service --rollback [--order <地址>]` 一条命令（`rollout undo` → 等就绪 → 回滚后自查 → 撤静默，前两步失败保留静默并写回滚单；带 `--order` 时自查只验健康与 5xx、不下单，失败也照撤静默并退出 1，见 [一键回滚](docs/design/release-rollback.md) 与 [回滚后自查](docs/design/rollback-post-check.md)），配了 `--alert-url` 时还会 `POST /release/rollback` 落一条 `kind=rollback` 记录，`GET /release/history` 能看出「发布 / 回滚」交替（见 [回滚也进监控](docs/design/release-rollback-record.md)）——上传失败只打 `[warn]`，不改变发布结论（见 [最近一次发布](docs/design/release-record.md)）。

Kafka 桥接的生产者参数落在服务侧配置里（模块不硬编码，也不出样例文件）：

```yaml
spring:
  kafka:
    producer:
      acks: all                    # 至少 leader + 全部 ISR 确认
      properties:
        enable.idempotence: true   # 生产者重试去重，免费保险
        max.in.flight.requests.per.connection: 5
athena:
  reliable-message:
    lock-timeout: 60s
    kafka:
      send-timeout: 5s             # 必须小于 lock-timeout，否则 SENDING 被别的实例回收导致重复投递
      consumer-id: order-service   # 可省，缺省取 spring.application.name
```

业务服务统一继承 `athena-service-parent`，只需声明自己特有的组件依赖（如 `athena-component-mybatis-plus`、`athena-component-seata`）。

库模块与组件模块默认关闭 `spring-boot-maven-plugin` 的 `repackage`，只有可运行服务显式设置 `spring-boot.repackage.skip=false`。

## 配置分层

配置分三处，职责不重叠：

| 位置 | 内容 | 作用范围 |
| --- | --- | --- |
| `common/athena-common-web/src/main/resources/athena-common.yml` | 日志格式、actuator 暴露面、OpenFeign 超时与拦截器 | 依赖 `athena-common-web` 的服务，显式引入后生效 |
| 各服务 `application.yml` | 服务名、端口、数据源、日志文件名 | 只影响该服务 |
| 各服务 `application-<profile>.yml` | 注册中心地址、路由、DEV 日志级别 | 对应 profile 激活时 |

共享配置通过 `spring.config.import: classpath:athena-common.yml` 显式引入，不再依赖 `common` profile：

```yaml
spring:
  profiles:
    active: dev,eureka-client
  config:
    import: classpath:athena-common.yml
```

引入的文件优先级低于服务自己的 `application.yml`，服务可以就地覆盖任何一项。共享配置里只允许放安全默认值（例如 `com.spring.cloud` 用 `INFO`），DEBUG 这类本地调试项放在 `application-dev.yml`。

网关是 WebFlux 应用，不依赖 `athena-common-web`，它的基线配置直接写在 `platform/athena-gateway/src/main/resources/application.yml`。

构建 profile：

- 默认构建包含公共、组件、平台、服务、监控五层，共 26 个模块（含聚合 pom 与 BOM），跑 1002 条用例。
- `extensions/` 里**带测试**的两个组件（redis、circuitbreaker-sentinel，共 14 条）已并入默认构建——它们原本只在 CI 带 profile 时才跑，本地 `mvn verify` 少这 14 条，容易假绿（见 [设计文档](docs/design/build-reactor-coverage.md)）。
- `-Pexamples` 带上示例工程，`-Pextensions` 带上 `extensions/` 里剩下的 5 个纯编译组件；CI 用 `-Pexamples,extensions`，避免这些模块长期不编译而腐化。
- 这条规矩有门禁：`scripts/check_reactor_coverage.py` 会检查「有 `src/test/java` 的模块是否都在默认 reactor 里」，`scripts/verify.sh` 与 CI 都跑（见 [设计文档](docs/design/reactor-coverage-guard.md)）。

## 运行前置条件

- 数据库连接通过环境变量注入：`DB_HOST`、`DB_PORT`、`DB_USERNAME`、`DB_PASSWORD`。
- JWT 密钥通过环境变量注入：`JWT_PRIVATE_KEY`、`JWT_PUBLIC_KEY`（或同名系统属性），缺失时签发/校验会直接报错。
- Seata 依赖 Nacos（默认 `127.0.0.1:8848`），未启动时事务相关服务无法完整运行。
- 用户数据表初始化脚本：`docs/sql/user.sql`（初始账号 `admin / 123456`，上线前务必修改）。
- 服务日志路径由环境变量 `LOG_PATH` 控制（默认 `./logs`），各服务写入 `${LOG_PATH}/<服务名>.log`。不要再往 `src/main/resources` 里放 `logback.xml`：它会把 Boot 默认的 `<root>` 叠上自己的一份，控制台每行日志写两遍（见 [控制台每行日志写两遍](docs/design/logback-double-console.md)）。
- 测试规范见 `TESTING.md`。

## 登录与鉴权

登录接口 `POST /user/login`（经网关访问），请求体：

```json
{"username": "admin", "password": "123456", "tenantId": "T000001"}
```

返回 `data.token`，后续请求把 token 放入请求头 `token`（不加 Bearer 前缀）。网关 `AuthGlobalFilter` 校验签名后，用 token 中的 `tenantId/companyId/userId` 覆盖同名请求头，并写入 `verifySignature=succed`；校验失败返回 401 与 `{"code":"401","message":"..."}`。

免鉴权路径通过 `athena.gateway.auth.whitelist` 配置，默认包含 `/user/login`、`/actuator/**`、`/v3/api-docs/**`、`/*/v3/api-docs/**`、`/doc.html`、`/webjars/**`。名单只增不减是安全风险（命中白名单等于不校验 token），所以每条命中都计到 `athena.gateway.auth.whitelisted{pattern=<配置项>}`：标签值是配置项本身、不是请求路径（否则 series 无界），OPTIONS 预检不计。跑一段时间后没有任何增量的条目就是死配置，可以删掉；默认名单本身也被 `GatewayAuthWhitelistConfigTest` 约束成「不许有 `/**`、不许出现业务前缀、不许被 yml 覆盖」。

网关路由统一写在 `platform/athena-gateway/src/main/resources/application.yml`（order、stock、point、user 四条，`lb://` 走服务发现），dev / k8s 两个 profile 只保留注册中心地址等差异项，不再各自声明路由；路由**不剥路径前缀**，`/point/lot` 原样转给下游的 `/point` 映射。Spring Cloud 2025.1 起属性前缀为 `spring.cloud.gateway.server.webflux.routes`；网关直接返回的错误响应体与服务端一致，都是 `Result` 结构（`code` 为字符串状态码，`message` 为提示语）。下游连不上（`ConnectException`、找不到实例）统一转 503「下游服务不可用，请稍后重试」，等不到响应（超过 `response-timeout`，默认 10s）转 504「下游服务响应超时，请稍后重试」，下游自己返回的 4xx/5xx 原样透传；两种转换分别计 `athena.gateway.downstream.failure{type=unavailable|timeout, route=<路由 id>}`（路由匹配前就失败的记 `route=unknown`），日志里带 route 与 path 便于定位。超时按路由收紧：stock、user 两条 3 秒（单表单行操作），order、point 两条保持 10 秒（下单含两次 Feign 与 Seata 分支事务、积分对账是全表扫描），用 `metadata.response-timeout`（毫秒）声明，没写的路由退回全局 10 秒兜底。**连接超时也按路由收紧**：`metadata.connect-timeout`（毫秒）order/point 2000、stock/user 1000，全局 `httpclient.connect-timeout=3000` 兜底——Reactor Netty 默认 30 秒，实例网络半瘫（SYN 有去无回）时会把声明了 3 秒超时的路由拖到 30 秒才失败，这是「配了 3 秒却挂半分钟」的根因。

生成 RSA 密钥（Base64 后写入环境变量，注意去掉换行）：

```bash
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out jwt_private.pem
openssl pkcs8 -topk8 -nocrypt -in jwt_private.pem -outform DER | base64 | tr -d '\n'   # JWT_PRIVATE_KEY
openssl rsa -in jwt_private.pem -pubout -outform DER | base64 | tr -d '\n'             # JWT_PUBLIC_KEY
```

## 下单链路与熔断降级

order-service 的下单接口统一返回 `Result`；下单入口只有 `POST /order/placeOrder`（体 `{requestNo, userId, commodityCode, count}`）：`requestNo` 是调用方生成的幂等键（必填、最长 64），同一个号重发只落一笔订单、只扣一次库存，响应 `data` 是订单视图 `{orderId, userId, commodityCode, count, money, duplicated}`，重发时 `duplicated=true` 且 `orderId` 是第一次那笔；**同一个 `requestNo` 配了不同的 `userId`/`commodityCode`/`count` 时返回 409**（`request-no-reused`，不拿旧单当成功）；库存不足等失败会连同占号行一起回滚，补货后同号可重试；老 `GET /order/placeOrder?userId=…` 已删除（405）；`order_request` 由后台任务按 30 天窗口分批归档（`athena.order.request-archive.enabled=true` 才装配，k8s 清单里已开），只删 `order_id` 已回填的行，另可开 `athena.order.request-archive.admin.enabled` + 把 `order-request-archive` 加进 exposure，用 `/actuator/order-request-archive` 看上一轮删除量/表行数/下一轮时间，或 `POST` 手动跑一轮（已有轮次在跑时返回 `skipped=true`，占号未回填的行不会被端点删掉）；演示端点 `/order/placeOrderCommit`、`/order/placeOrderRollback`、`/order/placePointCommit`、`/order/placePointRollback` 保留，内部每次生成 `demo-<uuid>`；stock-service 的 `/stock/deduct`、point-service 的 `/point/increase` 也返回 `Result`；库存扣减用一条 `UPDATE ... WHERE count >= ?` 完成判断与扣减，并发不超卖，`count` 只收正整数（否则 400），商品不存在 404、库存不足 409；扣减走 `POST /stock/deduct`（体 `{deductNo, commodityCode, count}`，`deductNo` 是幂等键），返回 `applied`/`remaining`，同号重发返回 `applied=false` 且库存不动，**同一个 `deductNo` 配了不同的 `commodityCode`/`count` 时返回 409**（`deduct-no-reused`，不拿旧凭证当成功），库存不足时事务回滚不留幂等记录、补货后同号可重试；扣减成功会在同一事务里写一行 `stock_ledger`（`kind=OUT`、`delta=-count`、`balance_after` 是扣完之后的余额、`ref_no` 用 `deductNo`）——余额只有一个数字时答不上「这 100 件怎么没的」，有了账本才能逐笔回答，也让「扣了没记 / 记了没扣」变成可查的事实；`GET /stock/reconciler` 一次跑八条检查：账实不符（余额 vs 账本末笔快照）、账链断裂（本笔快照 vs 上一笔快照 + 本笔变动，直接给出行 `id`）、扣减有记录但没账（以开账时间为下界，不把开账前的历史扣成漏账）、有库存但从未记账、**有账没货**（账本有、`stock_tbl` 里没有这个商品，按商品聚合给出账本行数与最新 `id`，见 [库存账本](docs/design/stock-ledger.md) 与 [有账没货](docs/design/stock-orphan-ledger.md)）、**调整凭据 ↔ 账本三向核对**（凭据无账 / 账无凭据 / 两边都在但商品、变动量、调整后余额有一项不符，三项都在报告里对照给出；「凭据无账」的下界取**账本自身最早一行**而不是硬编码 180 天——账本留 180 天、调整凭据留 365 天，中间那段凭据的账本行本来就已被归档删掉，硬编码窗口会天天误报，见 [调整凭据 ↔ 账本对账](docs/design/stock-adjust-ledger-recon.md)）；**默认读的是定时器最近那一轮的结论**（`source=CACHED`、`ageMinutes`、`round`，`data` 从报告变成 `{source, ageMinutes, round, success, failureMessage, checkedAt, durationMillis, report}`）——账本归档按 180 天窗口只留每商品末笔，会把账链断裂指向的那一行删掉，人工补账也会让「扣减无账」消失，**不是修好了，是证据没了**；要现查加 `live=true`；缓存是进程内存 8 轮、重启即空，缓存空时自动退回现查并标 `LIVE`；现查撞上正在跑的一轮时回缓存那一轮并标 `CACHED`（缓存也空才 503，不拿空报告冒充「一切正常」）（见[库存对账结论留在内存里](docs/design/stock-reconciler-last-round.md)）；定时对账默认关（`athena.stock.reconcile.enabled=true` 才装配，24h 一轮），一旦不平由 `AthenaStockReconcileMismatch` 报出来，只报告不自动修复；**失败轮单独计数**（`athena.stock.reconcile.failed`，只有调度失败记一次，被锁跳过与端点现查都不记）并由 `AthenaStockReconcileFailed` 报出来——失败时 `last.mismatch` 冻在最后一次成功那轮，所以那条告警说明的是「这一轮没查成」而不是「账都平」（见 [失败要能自己说话](docs/design/stock-reconcile-failed.md)）；`docs/sql/stock.sql` 末尾会给每个还没有账的商品补一条期初 `IN`（`NOT EXISTS` 幂等），老库上线前执行一次即可；order-service 的下单链路走 `POST /stock/deduct`，`deductNo` 用订单主键生成（`order-<id>`）；扣减只有这一个入口，老的 `GET /stock/deduct` 已删除（调用返回 405）；`stock_deduct` 由后台任务按 30 天窗口分批归档（`athena.stock.deduct-archive.enabled=true` 才装配，k8s 清单里已开；另可开 `athena.stock.deduct-archive.admin.enabled` + 把 `stock-deduct-archive` 加进 exposure，用 `/actuator/stock-deduct-archive` 看上一轮删除量/表行数/下一轮时间，或 `POST` 手动跑一轮，已有轮次在跑时返回 `skipped=true`）；账本同样有归档：`athena.stock.ledger-archive.enabled=true` 后按 180 天窗口分批删旧账，但**每个商品恒留最后一行**——账本是余额的推导依据，末笔快照删了，对账的「账实」那一栏就失去基准，久未动过的商品会从「账实一致」掉进「从未记账」（见 [账本保留与归档](docs/design/stock-ledger-retention.md)）；**对账刚点名过的账链断点行同样不删**——断点必然是窗口外的老行，归档当晚删掉它，第二天端点就什么都查不到，那不是修好了而是证据没了，所以每轮归档先读对账缓存里最近一个成功轮（不是最近一轮：失败轮没有结论）的 `brokenLinks[].id`，在 `WHERE` 里让一让，最多 `max-mismatch` 个（见 [归档绕开对账指认的行](docs/design/stock-ledger-archive-guard.md)）；归档默认关，k8s 清单里已开，另可开 `athena.stock.ledger-archive.admin.enabled` + 把 `stock-ledger-archive` 加进 exposure，用 `/actuator/stock-ledger-archive` 看删除量/账本行数/下一轮时间，或 `POST` 手动跑一轮；失败由 `AthenaStockLedgerArchiveFailed` 报出来。**订单侧履约对账**回答另一个问题：某笔订单到底扣了没有——`order_tbl` 与 `stock_deduct` 在两个库 join 不了，所以由订单侧发起、通过 `POST /stock/deduct/query`（一次最多 200 个号）批量问库存；订单表新加 `kind`（`STOCK` 扣库存 / `POINT` 走积分），**加列之前的历史单 `NULL` 不参与判定、只报 `unclassified` 计数**——商品码与积分码都是普通字符串，反推会造出一批假账；`GET /order/reconciler` 跑三条检查：缺扣（订单在、库存说没扣，有超卖风险）、数量不符、扣了但账本没记；**默认读的是定时器最近那一轮的结论**（`source=CACHED`、`ageMinutes`、`round`），因为告警说的「曾经有过」与现查的「现在没有」可以同时为真，值班要的是前者——要现查加 `live=true`，`limit`/`maxId` 只对现查有意义；**定时轮次不是每轮都看最新那几百笔，而是带游标从新往旧扫全表**（每轮扫 `limit` 笔，`sweepFromId` 是下一轮从哪个 id 往下扫，`null` 表示从最新开始；这一页没扫满或空页就回卷，失败轮与跳过轮不动游标——否则等于把一整页订单跳过一整圈，见 [对账别只盯最新那几百笔](docs/design/order-reconcile-sweep.md)；同一份读数还带 `sweptOrders`/`roundsSinceWrap`/`wraps`（这一圈已扫笔数、已跑轮数、累计跑完几圈，回卷归零，空表回卷不算一圈），用来自己算「这一圈还要多久」，见 [一圈扫了多少、走了几轮](docs/design/order-reconcile-sweep-progress.md)；再带一个 `lastLapAt`——最近一次完整跑完一圈的时刻，回答「这份结论最后一次把全表看一遍是什么时候」，见 [上一圈是几点跑完的](docs/design/order-reconcile-lap-time.md)）；缓存是进程内存 8 轮，重启即空，缓存空时自动退回现查并标 `LIVE`（见 [对账结论留在内存里](docs/design/reconcile-last-round.md)）；**库存查不动（降级/超时/非 0）时整轮判失败、返回 503 且一条结论都不产出**——熔断那一分钟把所有单报成超卖风险，下次真出事就没人信了；定时对账默认关（`athena.order.reconcile.enabled=true` 才装配，24h 一轮），不平由 `AthenaOrderFulfillmentMismatch` 报、连续失败由 `AthenaOrderReconcileFailed` 报（见 [订单履约对账](docs/design/order-fulfillment-reconcile.md)）。扣减被拒绝的原因计到 `athena.stock.deduct.rejected{reason=…}`：`invalid-body`、`invalid-deduct-no`、`invalid-commodity-code`、`invalid-count`（含超单次上限）、`not-found`（商品没建库存记录，404）、`insufficient`（库存不足，409，补货后同号可重试）、`deduct-no-reused`（`deductNo` 被复用但参数变了，409），与订单侧 `stock-insufficient` 对齐；幂等命中返回 `applied=false` 属成功响应，不计数；积分查询 `GET /point/flow?pointCode=...&limit=20` 一次返回余额与最近流水，`limit` 越界返回 400；人工调账 `POST /point/adjust` 默认关闭（`athena.point.adjust.enabled=true` 才装配，否则 404），`mode` 取 `COMPENSATE`（业务补偿，余额与流水同动）或 `REPAIR`（以流水为准修余额），审计行会记下当次的 `mode`；**同一个 `adjustNo` 配了不同的 `pointCode`/`mode`/`count`（`count` 仅 `COMPENSATE` 时比）时返回 409**（指标 `result=reused`，不拿旧账当重放；库里 `mode` 为 `NULL` 的老行只比账户）；调账记录用 `GET /point/adjust?pointCode=...&limit=20&beforeId=...` 倒序翻页（键集分页，`hasMore` 表示还有下一页）；积分扣减 `POST /point/deduct` 同样默认关闭（`athena.point.deduct.enabled=true` 才装配），`count` 只收正数，余额不足返回 409，`deductNo` 作幂等键；**同一个 `deductNo` 配了不同的 `pointCode`/`count` 时返回 409**（指标 `result=reused`，不拿旧流水当重放），只有账户与数量都对得上才算幂等命中（`result=duplicate`）。批次查询 `GET /point/lot?pointCode=...&limit=50&includeExpired=false` 返回剩余明细与 `balance`/`lotTotal`/`availableTotal`/`expiredRemaining`/`nextExpireAt`，明细排序与扣减顺序一致（第一条就是下一笔先消耗的批），默认只列可用批次，`includeExpired=true` 才带上过期未清的。

积分余额由批次构成（`point_lot`）：每笔入账同事务建一个批次，到期时间 = 入账时间 + `athena.point.lot.ttl`（默认 `365d`，`<=0` 表示永不过期）；扣减按「先到期先扣」消耗批次，永不过期的批次排在最后；`athena.point.expiry.enabled=true` 后定时清理到期批次（写 `point-expire:<lotId>` 负流水并扣余额，余额不足则整批回滚并记 `athena.point.expire.failed`）。**上线前必须执行 `docs/sql/point.sql` 末尾的批次回填脚本**，否则存量余额没有批次支撑，对账会报「余额与批次合计不一致」。任务另有一个管理端点 `/actuator/point-expiry`：读快照（是否在跑、累计轮数、整轮失败、最近一轮耗时与批次、下一轮时间），`POST` 同步跑一轮（已有轮次在跑时返回 `skipped=true`，不排队）。默认不装配，要同时打开 `athena.point.expiry.admin.enabled` 并把 `point-expiry` 加进 `management.endpoints.web.exposure.include`；只开其中之一时路径 404。

order 调用 stock / point 的 Feign 客户端挂了 `fallbackFactory`，下游 5xx 或超时按熔断组件策略降级：熔断打开返回 `503 下游服务已熔断，请稍后重试`，调用超时返回 `504`，其它异常返回 `503 下游服务暂不可用，请稍后重试`。降级由 `OrderServiceImpl` 转成 `ApiException`，本地订单事务随之回滚，不会出现「库存没扣、订单留下」。

下单成功后会往 `order.created` 发一条事件：`OrderServiceImpl` 在库存/积分调用成功之后，把事件写进本地消息表 `athena_outbox_message`（与订单同一个事务），再由可靠消息组件投递到 Kafka；事件 key 是 `order-created:{订单id}`，payload 是 `OrderCreatedEvent` 的 JSON。Kafka 不可用不影响下单成功，消息会留在表里按退避重试。可靠消息组件自带只读补偿巡检（`athena.reliable-message.patrol.*`，默认开、1 分钟一轮）：`athena.outbox.stale{status=pending|sending}` 是「超过超期线还没动」的条数，`athena.outbox.dead.age` 是最老死信滞留秒数，`athena.outbox.patrol.failures` 是巡检自身失败轮数；`athena.outbox.patrol.duration` 是最近一轮巡检耗时（秒，端点里是 `patrol.lastRunMillis` 毫秒），超过 30 秒持续 10 分钟会触发 `AthenaOutboxPatrolSlow`——单轮超过 `interval` 后 `scheduleWithFixedDelay` 会立刻接着跑，变成不间断扫表，这条告警就是拿来看这个正反馈的；`athena.outbox.patrol.runs` 是累计跑完的轮数（成功失败都算，导出为 `_total`）——它是这块唯一的单调信号：前面几个指标都是「最近一次读数」，巡检停摆时会冻在最后一轮的值上，若那一轮恰好健康就看不出问题，所以「最近 5 分钟零轮次并持续 10 分钟」单独出 `AthenaOutboxPatrolStalled`（`sum(increase(...[5m])) == 0`，多副本任一在跑就算活）。`pending-stale` 必须大于 `max-backoff`、`sending-stale` 必须大于 `lock-timeout`，配反了启动即失败。表本身也不再只增不减：`athena.reliable-message.outbox-archive.*`（默认关、保留 30 天、每小时一轮）只删已经投递成功的 `SENT` 行，`PENDING`/`SENDING`/`FAILED` 一条都不碰，删满窗口的分批消化并出 `athena.outbox.archive{result=deleted|failed}` 与 `athena.outbox.rows` 指标。`athena.reliable-message.outbox-archive.retention-by-topic.<topic>` 可以给个别 topic 单独设窗口（可长可短，最少 1 天，启动时校验）：默认档删除时会用 `topic NOT IN (...)` 把已配的 topic 排除掉——不排除的话，配了 90 天的审计 topic 照样会在第 30 天被默认档清掉，长窗口等于白配；各档共享 `max-batches` 预算（按配置顺序先覆盖档、后默认档），配的 topic 再多也不会一轮删得越狠，空批不占预算；归档指标不加 topic 标签，避免按业务主题炸出高基数。为此 `athena_outbox_message` 补了 `idx_status_updated (status, updated_at)`：没有它每删一批都要扫全部 `SENT` 行；历史库上线前先执行一次 `ALTER TABLE athena_outbox_message ADD KEY idx_status_updated (status, updated_at)`。`GET /actuator/outbox`（需 `athena.reliable-message.admin.enabled=true`）的概览除了四类状态计数和死信摘要，还带 `patrol`（`stalePending`/`staleSending`/`deadAgeSeconds`/`failures`）与 `archive`（`deleted`/`failed`/`rows`）两个读数快照；对应组件没装配时字段是 `null` 而不是 0，读数是上一轮快照、最多滞后一个 `interval`。两个快照都带 `nextRunAt`（预计下一轮执行时间 = 本轮结束 + `interval`，启动后立刻有值）：`stalePending=0` 到底是「真的干净」还是「巡检没在跑」，看这个时间是不是新鲜的就能分清；任务跑得比间隔还长时它会显示成过去时间，这本身就是要传达的信息。下单被拒绝的原因单独计数到 `athena.order.request.rejected{reason=…}`，reason 是闭集：`invalid-body`、`invalid-request-no`、`invalid-user`、`invalid-commodity`、`invalid-count`、`in-flight-conflict`（同一 requestNo 正在处理）、`stock-insufficient`（库存 409，业务结果）、`downstream-unavailable`（熔断/超时/5xx）。HTTP 状态码只有 400/409/503 三个，靠 reason 才能分清「是某个客户端在发错参数」还是「库存卖完了」还是「下游挂了」；幂等重放成功不计数。order-service 需要先执行 `docs/sql/order.sql` 与 `docs/sql/reliable-message.sql`。

熔断默认策略（`athena.circuitbreaker.*`）：失败率 50%、最小调用 10 次、滑动窗口 20、打开 10s、超时 3s。本地要缩短演示时间可临时调小 `minimum-number-of-calls` 与 `sliding-window-size`。`Result` 需要保留无参构造（`@NoArgsConstructor`），否则 Feign 侧 Jackson 反序列化会失败并被当成下游异常处理。

## spring-cloud-eureka-server

http://localhost:8761


## spring-cloud-admin-server

http://localhost:8762

## log

日志由 `logging.file.name` 输出到文件，路径取 `${LOG_PATH:./logs}/<服务名>.log`。默认写在进程工作目录的 `logs/` 下，容器或 k8s 部署时把 `LOG_PATH` 指到挂载卷（如 `/var/log`）即可；不要直接把默认值设成 `/var/log`，非 root 用户运行时会因无写权限启动失败。


## Spring Boot Admin

### Logfile Viewer

application.properties
logging.file.name=/var/log/sample-boot-application.log
logging.pattern.file=%clr(%d{yyyy-MM-dd HH:mm:ss.SSS}){faint} %clr(%5p) %clr(${PID}){magenta} %clr(---){faint} %clr([%15.15t]){faint} %clr(%-40.40logger{39}){cyan} %clr(:){faint} %m%n%wEx 


## api-docs 聚合（springdoc）

`athena-api-docs` 用 Springdoc OpenAPI 聚合各服务文档（knife4j 无 Spring Boot 4 版本）。

http://localhost:8061/doc.html

## maven package skip test

cmd中执行

mvn clean package -Dmaven.test.skip=true

mvn -Prelease-nacos clean install -U -Dmaven.test.skip=true

## Prometheus

示例工程 micro-service1 的 prometheus endpoint（需 `-Pexamples` 构建后启动）

http://localhost:8081/actuator/prometheus

## 可观测性

每个服务通过 `athena-component-monitoring` 引入 actuator 与 Prometheus 注册表，只暴露 `health`、`info`、`metrics`、`prometheus` 四个端点：

| 端点 | 用途 |
| --- | --- |
| `/actuator/health` | 存活/就绪检查，不返回组件细节 |
| `/actuator/prometheus` | Prometheus 抓取入口，指标带 `application` 标签 |

覆盖范围：四个业务服务通过 `athena-service-parent` 继承，网关与 Eureka 单独声明，`athena-alert-service` 在自身 pom 里声明（它不继承 `athena-service-parent`）。`athena-admin-server` 只暴露 `health`、`info`，作为监控面板本身不需要被 Prometheus 抓取。

网关另有一个只读诊断端点 `/actuator/gateway-routes`（bean 默认装配，`athena.gateway.routes-endpoint.enabled=false` 可关）：逐路由给出**实际生效的两个超时**——响应超时 `timeoutMillis` + `timeoutSource`、连接超时 `connectTimeoutMillis` + `connectTimeoutSource`（来源含义相同，连接超时里 `0` 表示明确不设超时），顶层另有 `globalTimeoutMillis` / `globalConnectTimeoutMillis`；「连不上」和「连上了不返回」是两类故障，必须分开看、`lb://` 服务名与注册中心里的实例数；查实例数失败只降级成 `instanceCount=null` + `instanceError`，端点不会因此 500。它会把内网服务名和实例数摊开，所以**没有**进默认的 `management.endpoints.web.exposure.include`——排障时在网关配置里显式加上 `gateway-routes` 再重启，用完记得撤掉。

`/actuator/shutdown` 默认关闭。如果确实需要远程停机，必须在目标服务的配置里单独打开，并且不要把它放进网关的免鉴权白名单。

启动观测栈（Prometheus + Grafana）：

```bash
cd deploy/monitoring
docker compose up -d
```

- Prometheus：http://localhost:9090，抓取宿主机各服务的 `/actuator/prometheus`；服务没启动时对应 target 显示 down 属正常。
- Alertmanager：http://localhost:9093，规则触发后由它分组、抑制、渲染通知；配置在 `deploy/monitoring/alertmanager/`（`alertmanager.yml` + `templates/athena.tmpl`），两个 receiver 默认不带通道，接钉钉/飞书只改 `receivers`（注意 `webhook_configs` 不渲染模板，正文里要带手册链接得用 `msteams_configs`/`slack_configs` 并挂 `athena.subject`/`athena.body`）。
- Grafana：http://localhost:3000（admin/admin），已预置 Prometheus 数据源（uid 固定为 `prometheus`），并自带一块 **athena 拒绝与失败** 看板（`deploy/monitoring/grafana/provisioning/dashboards/athena-rejections.json`，folder `athena`）：下单与库存两侧的拒绝速率按 reason 堆叠、拒绝构成饼图、扣减结果构成（真扣了/幂等命中/被拒绝）、库存扣减拒绝率、网关下游失败、outbox 滞留/死信/巡检耗时、积分过期任务的耗时与轮数。顶部 `job` 变量可只挑一个服务看。资源口径另有一块 **athena 运行时** 看板（`athena-runtime.json`，uid `athena-runtime`）：JVM 堆（已用 vs 上限，上限过滤掉 `-1` 的分代）、GC 暂停占比、线程数、HTTP 速率（按 outcome）、P95 延迟（按 uri）、5xx 比例、Hikari 连接池（活动/等待/上限、获取耗时、获取超时），以及一行「归档任务」：订单/库存归档的 1 小时删除行数、失败轮数、幂等表行数与单轮耗时（口径见 [归档看板](docs/design/archive-dashboard.md)）。P95 依赖 `management.metrics.distribution.percentiles-histogram.http.server.requests=true`（已写在 `athena-common.yml`，默认只有 count/sum/max，没有桶取不到分位）。5xx 比例 > 5% 持续 5 分钟且流量 > 0.2 req/s 触发 `AthenaHttpServerErrorRateHigh`；流量门槛是必要的，低流量下 1 个 500 / 3 个请求就是 33%。服务包里的 JDBC 驱动也有护栏：驱动由 `athena-component-mybatis-plus` 以 runtime 传递，`verify.sh` 的 `[packaging]` 会拆开每个 `*-execute.jar` 检查 `BOOT-INF/lib/mysql-connector-j*.jar`，缺了直接失败（原因与排查见 [服务包里的 JDBC 驱动](docs/design/service-jdbc-driver-packaging.md)）。
- 消费侧指标：`athena_consumer_messages_total{consumer,result}` 与 `athena_consumer_duration_seconds`，由 `ReliableKafkaListener` 自动打点；告警规则见 `deploy/monitoring/prometheus/rules/athena-consumer.yml`（失败 / 重复率过高 / 处理变慢）。
- 测试容器只认自己的：55 个测试文件里的 58 处容器构造都打了 `io.jxf.project=jxf-cloud`，`verify.sh` 在开工前、构建后、被 Ctrl-C 三个时机只按这个 label 清（`--keep-containers` 可关）。`label=org.testcontainers=true` 是 Testcontainers 给所有容器打的标记，按它清就是按机器清——第 73 件收尾就误删过别的仓库刚起的构建（见 [58 个测试容器，只有一个能认出来是谁起的](docs/design/testcontainers-own-label.md)）。
- 抖一次就自动重跑一次：`label=org.testcontainers=true` 这个标记去不掉，别的仓库按它清容器时会把我们正在跑的库一起删掉，本侧拦不住。`verify.sh` 的 `should_auto_rerun` 在三个条件同时成立时自动重跑一次——开工时同机有别的构建（CI 上自然不成立）、失败命中容器层症状（`Communications link failure` 等）、还没重跑过（`ATHENA_AUTO_RERUN` 未设置）；重跑只复跑失败的模块（复用 `--rerun-failed`），还红就按普通失败处理，`--no-auto-rerun` 可关。实测：真造一次抖动 → `BUILD FAILURE (222s)`、12 条 ERROR → 自动重跑 → `BUILD SUCCESS (271s)`、163 条全绿（见 [容器跑到一半被人删了，测试只会说「连不上库」](docs/design/testcontainers-killed-midrun.md)）。
- 测试连库带双层超时：48 处 `new MySQLContainer(...)` 统一 `connectTimeout=5000`、`socketTimeout=60000`，容器构造一处定义、`getJdbcUrl()` 全类共用。MySQL 驱动的默认是 `socketTimeout=0`（**永不超时**），容器冻结时查询会一直等——实测把容器 `pause` 住 82 秒，日志一行没涨、一条用例都没失败。注意边界：`SO_TIMEOUT` 只管**读**，卡在**写**（对端窗口归零）时由 TCP 重传兜底，约 6 分钟，不是这条配置治好的。`scripts/check_test_timeouts.py` 守「新写的测试类不漏这两行」，超时抛出的 `Communications link failure` 正好接上自动重跑（见 [库不响应的时候，测试会一直等下去](docs/design/testcontainers-query-timeout.md)）。
- 测试里的等待必须有上限：8 处无参 `CountDownLatch.await()` 都是「起跑线」或「让另一个线程持着锁」，`countDown()` 也在测试里——前一步本该失败时不会报错，只会让用例永远不结束（主线程挂死，非 daemon 线程还能让 JVM 不退出、fork 卡住）。统一改成主线程 5 秒并断言、后台线程 30 秒，`scripts/check_test_waits.py` 守「新写的并发测试不漏超时，且不超过 60 秒」。变异验证：把 holder 线程的 `countDown()` 注释掉 → **5.020 秒**失败而不是挂住（见 [测试里的等待没有上限](docs/design/test-waits-without-timeout.md)）。
- 主题名只认一处：`order.created` 在 6 处各写一遍——order 的 `DEFAULT_TOPIC` 常量、三个服务的 yml、两处 `@KafkaListener` 的默认值。三种失真都不报错：改了 yml 忘改默认值（key 缺失时才生效）、改了 key 名忘改注解（默认值静默顶上，配置形同不存在）、生产与消费各写错一个字符（消息堆在没人订的主题上，消费端 lag 一直是 0，恰好看不出来）。`scripts/check_kafka_topics.py` 三条判据：默认值 == 同模块 yml 的值、引用的 key 必须被配置、消费侧订阅的 topic 必须有生产侧发布。实测把 point 两侧一起改成 `order_created`：单测 4 条全绿、集成测试红 2 条但每条挂满 60 秒，门禁 0.1 秒说清是哪个 topic 没人发（见 [同一个 topic 名，六处各写一遍](docs/design/kafka-topic-single-source.md)）。
- 告警的 `for:` 与手册正文的「持续 N」对账：`for: 10m` 与手册里「持续 10 分钟」是同一份事实写在两个文件里，而调 `for:`（告警太吵就拉长、漏报就缩短）改的是一个 yaml 字符串，`git diff` 里看不出手册有事——手册写 10 分钟、实际等 30 分钟，值班会按「刚抖了一下」处理一件已经持续半小时的事。`scripts/check_alert_for_duration.py` 一条判据：正文写的「持续 N」必须有一个等于 `for:`（单向：没写不报，现有 28 条本来就没写）。现状 45 条告警 / 45 个章节 / 17 条写了持续时间，0 处失真。另外两根线（`runbook_url` 锚点、`<a id>` 与章节名）已由 `[runbook]` 判据 5 与 `[alertmanager]` 判据 3 管着，没有重复实现（见 [调了 for:，值班手册还停在旧话](docs/design/alert-for-duration.md)）。
- 指标名的三处对账：仓库里 70 个指标声明散在三种落脚方式里（`static final String` 常量、`Gauge/Counter/Timer.builder(...)`、`registry.counter(...)` 直调），而引用它们的地方有四处（看板 `targets[].expr`、告警规则 `expr`、promtool 测试 `expr`、以及人读的注释）。`scripts/check_metrics_consistency.py` 把前三种声明点收齐、把 Prometheus 的类型后缀循环剥掉再比，任何一处表达式引用了不存在的指标都直接红——那意味着面板静默空白、告警永远不触发，而 promtool 测试因为样本是自己造的还会一直绿。`athena.release.*` 另有一条更严的：声明了就必须有看板，不能只在告警里出现（见 [70 个指标声明，先前只有 7 个有人看着](docs/design/metric-declaration-reconciliation.md)）。确实要引用外部 exporter 的指标，登记在 `deploy/monitoring/metric-waivers.txt`，双向校验、过期会报。
- 积分对账指标：`athena_point_reconcile_mismatch_total`（累计）与 `athena_point_reconcile_last_mismatch`（最近一轮），只在 point-service 打开 `athena.point.reconcile.enabled=true` 后出现；告警规则见 `deploy/monitoring/prometheus/rules/athena-point-reconcile.yml`（最近一轮不一致 > 0 持续 10 分钟）。
- 库存幂等表归档：`athena_stock_deduct_archive_total{result=deleted|failed}` 与 `athena_stock_deduct_rows`，只在打开 `athena.stock.deduct-archive.enabled=true` 后出现；告警规则见 `deploy/monitoring/prometheus/rules/athena-stock-deduct.yml`（归档持续失败 / 表行数只增不减）。
- 下单幂等表归档：`athena_order_request_archive_total{result=deleted|failed}`、`athena_order_request_rows` 与 `athena_order_request_archive_duration_seconds`（最近一轮耗时），只在打开 `athena.order.request-archive.enabled=true` 后出现。
- 库存扣减结果：`athena_stock_deduct_applied_total{applied="true|false"}`——`true` 真的改了库存，`false` 撞幂等键没动。两者加拒绝原因就是全部请求，面板按这个口径画构成；拒绝率的分母只算 `applied=true + 拒绝`，幂等重放不进去，否则重复提交越多越显得「健康」。
- 库存拒绝原因：`athena_stock_deduct_rejected_total{reason=…}`，六个 reason 见上；与订单侧 `athena_order_request_rejected_total{reason="stock-insufficient"}` 是同一件事的两端，上面那块看板已把两组放在一起对比。
- 消费积压：`athena_kafka_consumer_lag{group,topic,partition}`、`athena_kafka_consumer_members{group}`、`athena_kafka_consumer_collect_success`，由 `ConsumerLagMonitor` 用 `AdminClient` 定时采「已提交 offset vs 分区最新 offset」；只在打开 `athena.reliable-message.kafka.lag.enabled=true` 后出现（默认关），告警规则见 `deploy/monitoring/prometheus/rules/athena-kafka-lag.yml`（有积压且无消费者 / 积压过高 / 采集失败）。上面那组指标讲「处理得对不对」，这组讲「有没有在落后」。
- 积分过期指标：`athena_point_expire_expired_total`（已过期积分总量）与 `athena_point_expire_failed_total`（单批失败次数），只在打开 `athena.point.expiry.enabled=true` 后出现；失败批次的账已不平，由上面的对账告警兜住。任务自身的心跳另有三条：`athena_point_expire_runs_total`（累计轮数，成功失败都算）、`athena_point_expire_duration_seconds`（最近一轮耗时）、`athena_point_expire_round_failures_total`（整轮抛异常次数）；告警见 `rules/athena-point-expiry.yml`——近 2 小时零轮次持续 30 分钟报停摆（窗口是默认 1h interval 的两倍，改 interval 要同步改），整轮失败 10 分钟后报，单轮超过 1800s 报慢。
- 订单履约对账指标：`athena_order_reconcile_mismatch_total{check=missing-deduct|count-mismatch|not-ledgered}`（累计）、`athena_order_reconcile_last_mismatch`（最近一轮总数）、`athena_order_reconcile_failed_total`（失败轮数），只在 order-service 打开 `athena.order.reconcile.enabled=true` 后出现；规则见 `deploy/monitoring/prometheus/rules/athena-order-reconcile.yml`。
- 两端对账告警：`AthenaStockInsufficientNotMatching`（`rules/athena-rejection-cross-check.yml`）比较订单侧 `athena:order_stock_insufficient:rate5m` 与库存侧 `athena:stock_insufficient:rate5m`，差值持续 10 分钟超过 0.2 次/秒就报——订单说没货、库存侧却没记录，说明请求没走到库存服务（网关 503/504、熔断降级）。反向差不报（库存可能被别的调用方直接打）。
- 告警：在 Grafana 里建 alert rule，Webhook 指向 `http://host.docker.internal:8085/alertByGrafana`，由 `athena-alert-service` 接收并记录。Alertmanager 那一路走 `/alertByAlertmanager`：落 `alert_event` 供 `/alert/ack` 确认，并在「首次响」时往外推一条 webhook 通知（`athena.alert.notify.webhook.enabled=true` + `url`，默认关；配了 `secret` 就带 `X-Athena-Signature: sha256=…`；`min-severity` 可以只推 warning 以上（默认 `none` 全推，`resolved` 与 severity 缺失永远推，值写错启动即失败，见 [按严重度过滤出站](docs/design/alert-notify-severity-filter.md)）；恢复（`FIRING`→`RESOLVED`）也推，报文 `status=RESOLVED` 并带 `endsAt`；Alertmanager 重投、以及「没见过它响就来的恢复」都不推；发送失败记 `athena.alert.notify{result=failed}` 并把这条落进 `alert_notify_retry` 按退避重发（10s→20s→40s→80s，5 次还发不出去转死信），`GET /alert/notify/retries/summary` 看还有几条没发出去、`POST /alert/notify/retries/{id}/replay` 手工重投死信，指标 `athena_alert_notify_retry_total{result=queued|sent|failed|exhausted|replayed}` 与 `athena_alert_notify_retry_pending`；死信不会永远留着：超过保留窗口（默认 30 天，按 `updated_at` 算，下限 7 天）的 `DEAD` 由独立定时器（默认 1h）分批删掉，`PENDING` 一条都不碰，`POST /alert/notify/retries/purge` 手动清一轮，summary 里 `retentionDays`/`lastPurged`/`nextPurgeAt` 是它的读口（见 [死信清理](docs/design/alert-notify-retry-archive.md)）；这条链路自己也会报警：`athena_alert_notify_retry_pending > 0` 持续 20 分钟（通知全卡住，群里一条都收不到）、`athena_alert_notify_retry_dead > 0` 持续 5 分钟（某条通知彻底没送达）、清理失败 1 小时内有增量，见 [重投与死信的告警](docs/design/alert-notify-alerting.md)；`alert_event` 也不再只增不减：超过保留窗口（默认 180 天，按 `received_at` 算，下限 30 天）的**已恢复**事件由独立定时器（默认 24h）分批删掉，`FIRING` 一行都不碰——它不是历史，是「现在还在响」的事实；删完事件再清随之变成孤儿的确认记录（`alert_ack` 每条告警只留最近一次，事件删干净后就没有意义了），`GET /alert/events/retention` 预演会删多少（`deletable`/`orphanAcks`/`firing`）、`POST /alert/events/purge` 立即跑一轮，指标 `athena_alert_event_purged` 与 `athena_alert_event_retention_failed`（见 [告警事件留存](docs/design/alert-event-retention.md)）；不管发没发出去，仍给 Alertmanager 回 200）。

`athena-point-service` 是 `order.created` 的账务消费者：按订单金额（每 1 元 1 分，向下取整）给下单用户加积分，账户维度是 `userId`。它需要执行 `docs/sql/point.sql`（积分账户 + 流水 + 调账审计 + 批次，流水上的 `uk_message_id` 是比去重表更长久的幂等键）与 `docs/sql/reliable-message.sql`。`placePoint` 演示接口仍走同步 Feign、按 `pointCode` 记账，两条路径账户不重叠。**幂等键被复用且参数不一致时，扣减/调账/入账三条路径都会往 `point_idempotency_conflict` 写一条明细**（`kind` 取 `DEDUCT`/`ADJUST`/`CREDIT`，`expected_*` 是库里那一笔、`actual_*` 是这次请求），明细走独立事务，409 回滚后仍在；`GET /point/idempotency-conflict?kind=&bizKey=&limit=20&beforeId=` 倒序键集翻页查询（`kind` 闭集、`bizKey` 精确匹配（空白忽略、上限 128 字符，走 `idx_biz_key`，可与其他条件任意组合）、`limit` 1~100、越界 400），明细写失败只打 `WARN`，不影响主流程。入账结果计到 `athena.point.credit{result=…}`：`applied`（真入账）、`duplicate`（同参重放）、`reused`（同一个 `messageId` 装了另一笔账）；**同一个 `messageId` 配了不同的 `pointCode`/`count` 时不入账**，只记 `reused` 并打 `WARN` 带两边的值——消费链路上不抛异常，避免一条脏数据把健康消息一起拖进死信。这张表也不再只增不减：`athena.point.conflict-archive.*`（默认关、保留 90 天、每小时一轮、单批 500 行、单轮最多 20 批）只删 `created_at` 早于窗口的行，分批消化并出 `athena.point.conflict.archive{result=deleted|failed}`、`athena.point.conflict.rows`（每轮归档后采样一次）与 `athena.point.conflict.archive.duration` 指标；`retention` 不得短于 7 天、`batch-size`/`max-batches` 必须为正，配错启动即失败。为此补了 `idx_created (created_at)`：`(kind, created_at)` 最左前缀是 `kind`，服务不了只按时间扫窗口，已建过表的库上线前要执行一次 `ALTER TABLE point_idempotency_conflict ADD KEY idx_created (created_at)`。删掉的只是追溯证据，幂等仍由 `uk_deduct_no`/`uk_adjust_no`/`uk_message_id` 保证，所以窗口比 `point_flow`（30 天）更长。冲突本身另有独立计数：`athena.point.conflict{kind=deduct|adjust|credit}` 数成功写入的明细条数（=冲突发生次数），`athena.point.conflict.failed` 数写失败（表缺失、库不可用）——不与 `athena.point.*{result=reused}` 合并，前者答「冲突总量」、后者答「某条路径的结果分布」；`kind` 不用 `biz_key` 做标签（基数等于业务笔数），要按钥匙查就走 `?bizKey=`。

`athena-alert-service` 同时是 `order.created` 的消费者（只打通知日志，用于验证消费模板）。它需要自己的 MySQL 库并在库里执行 `docs/sql/reliable-message.sql` 的 `athena_consumed_message`，连接信息走 `DB_HOST`/`DB_PORT`/`DB_USERNAME`/`DB_PASSWORD`，Kafka 走 `KAFKA_BOOTSTRAP_SERVERS`。
- Spring Boot Admin：http://localhost:8762，从 Eureka 发现服务后展示状态与日志。

## kubernetes

九个 Deployment（eureka、gateway、user、order、stock、point、api-docs、admin、alert）统一配三段探针：

- `startupProbe` 打 `/actuator/health/liveness`，每 5 秒一次、最多 24 次（120 秒启动窗口），慢启动不会被 liveness 误杀；
- `readinessProbe` 打 `/actuator/health/readiness`，连续 3 次失败才摘流量，`timeoutSeconds: 3` 给 JVM 留出 GC 停顿余量；
- `livenessProbe` 只依赖 `livenessState`，**数据库只在 readiness 分组里**：库挂了摘流量等人修，不重启整个集群；
- `terminationGracePeriodSeconds: 40` 配 `server.shutdown=graceful` + `spring.lifecycle.timeout-per-shutdown-phase: 20s`，滚动发布不丢在途请求。

网关与 Eureka 的 readiness 只有 `readinessState`（网关无数据库，Redis 限流是 fail-open，不该因此摘掉入口）；alert-service 有消费去重表，readiness 含 `db`。

网关额外带一条 `gatewayRoutes`：路由表为空时 readiness 转 503 摘流量。进程活着但没有路由，等于把每个请求都答成 503，k8s 层面完全看不出来。它只看网关自己（路由数是否大于 0），**不探下游实例**——否则任何一个业务服务挂掉都会摘掉唯一入口。

清单与整体回归用 `./scripts/verify.sh` 一条命令跑完（全量构建 + 全部用例 + 清单校验 + 指标闭环校验，失败只打摘要），只改清单时用 `./scripts/verify.sh --k8s-only`；开跑前它会先扫一遍 `ps`，同机有别的 `mvn` 在跑就提示一句（`--strict-quiet` 变失败，`--preflight-only` 只看这一项，见 [跑批前看看机器上还有谁](docs/design/verify-preflight.md)）；细节见 `TESTING.md`。指标闭环可以单独跑：`python3 scripts/check_metrics_consistency.py --root .`（带 `--selftest` 会自测这条检查本身，见 [发布指标闭环](docs/design/release-metrics-consistency.md)）；`TESTING.md` 与 `README.md` 里写死的计数（告警几条、curl 示例几条、规则几个文件几组）由 `python3 scripts/check_doc_numbers.py --root .` 对账，写错了会指出文件与行号（见 [文档数字对账](docs/design/doc-numbers-check.md)）。

镜像构建按清单推导：`./scripts/build-images.sh` 会把 `deploy/kubernetes/*.yaml` 里声明的每个 `athena/*` 镜像都建一遍，并验一次结构（`/app/app.jar`、`/app/lib`、运行用户 10001）；`--list` 只看不建。清单加一个服务它就自动多验一个，CI 的 `Build runtime images` 就是调它（见 [清单声明 9 个镜像，CI 只构建 3 个](docs/design/image-build-coverage.md)）。

门禁也得有人讲：`python3 scripts/check_gate_docs.py` 把「`scripts/` 里有哪些门禁」和「`README.md` 里讲清了哪些」对一次账——每个 `check_*.py` 的名字都要在这里出现至少一次。只认「出现」，文案长短与准不准判不了；只认 `check_*.py`，`verify.sh`、`smoke.sh`、`lib` 不在范围内。道理是：文档写了门禁没实现是「假的承诺」，门禁实现了文档没写是「没人知道它在守什么」——一个没人理解的红色构建，最常见的处置是加豁免、或者干脆绕开。反方向（这里提到、脚本不存在）由路径门禁与门禁接线对账管着。

脚本参数守护：`python3 scripts/check_release_params.py` 只查一种写法——`local x="$1"` 收了位置参数，函数体里却一次都没用它。第 118 件那个 bug 就是这样：`rollback_history_text` 把 `$1` 存进 `image`，URL 里拼的却是全局 `$DEPLOY_IMAGE`，于是「候选版以前被打回过几次」数成了「当前这版」的回滚历史——数据是真的，主语是别人的。bash 不会为此报错，`bash -n` 照样通过，桩不看参数、断言只查 `kind`，自检也全绿；只有把「调用方给的值」静默换成别的，才是对的形状。

读口总账：`python3 scripts/check_release_reads.py` 要求 `release.sh` 里每个 `/release/*` 请求地址都表态——要么带 `$(env_param)` 按环境（kubectl context）筛，要么进名单并写明为什么不。环境这一维用了八件才铺开，光看代码分不出「漏了」和「有意不按」，所以把「故意不按」的写成名单。只认真正发请求的地址：单子上给人点的链接、回执里打印的 `[ok] 报告已进监控`、建议人执行的 cleanup 命令都不算——它们不发请求。

seata 只有一份配置：`python3 scripts/check_seata_config.py` 要求 dev 与 k8s 两侧的 seata 配置逐字一致（显式开关 + `file` 注册 + 直连），`application-k8s.yml` 只允许覆盖地址。第 61 件把 k8s 侧定死后，dev 侧还留着「通过 Nacos 发现 seata-server」那段，而 nacos 客户端根本不在 classpath 里（seata starter 排除 `io.seata`、换成 `org.apache.seata`），`registry.type: nacos` 一起就 `NoClassDefFoundError`，`globalTransactionScanner` 是启动期 bean，服务直接起不来——当时能跑只是因为 `drill.sh` 与全部 IT 都加了 `--seata.enabled=false`。

端口两侧对账：`python3 scripts/check_k8s_ports.py` 按清单里的 `image: athena/<name>` 找到对应模块，把 `containerPort` 与该模块 `application.yml` 的 `server.port` 比一遍——两处各写一次同一个事实，改了这边忘了那边时探针照样落在 `containerPort` 里、校验全绿，服务却不在那个端口上监听。它由 `scripts/verify.sh` 的 `check_k8s` 与 CI 的 `Check k8s port mapping` 调起，改 `server.port` 就得同步清单（见 [清单的端口与服务端口对不上](docs/design/k8s-port-mapping.md)）。

Service 接线：`python3 scripts/check_k8s_wiring.py` 验 Service 的 `selector` 选得到 Pod、`targetPort` 落在被选中 Pod 的容器端口里，以及 Deployment 的 `selector.matchLabels` 是 `template.labels` 的子集。端口错了是 Pod 起不来（很吵），这三条错了是 Pod 全绿但 503（很静），所以单独一条门禁（见 [Service 选不到 Pod](docs/design/k8s-service-wiring.md)）。

引用与 Job 约束：`python3 scripts/check_k8s_refs.py` 验 `configMapKeyRef` / `secretKeyRef` / `envFrom` / volume 指向的名字与 key 都存在（apply 阶段 k8s 不校验这些），以及 Job 有 `activeDeadlineSeconds`——`backoffLimit` 只限重试次数，卡在锁或 DNS 上会一直挂着。回填 Job 的 600 秒上限就是这么来的（见 [引用悬空与 Job 的时长上限](docs/design/k8s-manifest-refs.md)）。

上线前要换的值：`deploy/kubernetes/placeholders.txt` 登记每一项「上线前必须替换」的占位值，`python3 scripts/check_placeholders.py` 双向比——ConfigMap 里不许出现占位值（它直接生效）、Secret 里的占位值必须登记、登记项一旦不再是占位就报错（说明真凭据被提交进了仓库）。注意 `scripts/release.sh` 不看这些，发布前仍要人工确认 Secret（见 [上线前会漏换的那几个值](docs/design/k8s-placeholders.md)）。

连库用的账号：`python3 scripts/check_db_account.py` 管另一件事——服务进程不许拿 `root` 连库。它要求每个 `spring.datasource.username` 读的变量名与清单 Secret 提供的 key 逐字一致（`monitor/athena-alert-service` 曾经读 `DB_USER`，注入在它身上一直没生效），账号不许是 `root`/`admin`/`sa`/`postgres` 这类管理员名，且必须在 `docs/sql/account.sql` 里有 `CREATE USER`。换库账号时三处一起改：配置里的变量名、清单 Secret 的值、`account.sql` 里的建账号与授权（见 [alert 读的是 DB_USER，清单给的是 DB_USERNAME](docs/design/db-account.md)）。

文档里的路径：`python3 scripts/check_doc_links.py` 把「文档说文件在哪」和「文件真在哪」对一次账——Markdown 相对链接与正文里的仓库路径（`docs/`、`scripts/`、`deploy/` 等顶层目录打头的）都必须存在，改名、搬目录、删文件都会红。讲历史或示例的路径写进 `scripts/doc-links-waivers.txt`，清单双向校验，豁免过期同样报错（见 [文档里指的每个文件都得在](docs/design/doc-links.md)）。建库顺序见 [docs/sql/README.md](docs/sql/README.md)。

设计文档的入口：`python3 scripts/check_design_index.py` 把「`docs/design/` 里有哪些文档」和「索引 `docs/design/README.md` 挂了哪些」对一次账——每份设计文档都要在索引里以链接形式出现，只认 `](路径.md)`、不认正文提到，带锚点算挂上。漏挂的文档在目录里就是暗格：搜得到的人能看，按索引翻的人永远不知道它在。反方向（索引里有、磁盘没有）由上面的路径门禁管。

文档点名的测试类：`python3 scripts/check_test_class_names.py` 把「设计文档说这件事有测试守着」和「仓库里真有这个类」对一次账——文档里出现的每个测试类名都要在 `src/test/java` 下找得到同名 `.java`。设计文档的「验证计划」是写下那天的事实，落地时类名常常拆开、抽成 `IntegrationTest`、并进相邻的类，那一段没人回头改；盘查 648 处引用有 9 个在仓库里找不到，照着文档里那个名字跑 `-Dtest=` 只会拿到 `No tests were executed`，而文档还在说这件事有人守着。确实要提到别的仓库的类（`verify-preflight` 里「同一台机器上还有谁在跑」那类说明），写进 `docs/test-class-waivers.txt`，清单双向校验、豁免过期同样报错（见 [文档里点名的测试类，仓库里没有](docs/design/doc-test-class-names.md)）。

用例数得从构建产物里数：`python3 scripts/check_test_cases.py` 把 `TESTING.md` 基线句里那串「1002 条全绿——common-core 1 / … / alert 271」和 `target/surefire-reports` 的读数对一次账——17 个模块的逐项数与合计都要对上。这串数字是上一轮构建的回忆，每加一条用例就得手工改一项再改总数：改漏没人知道，改错更糟（本项目就出现过文档写 986、CI 实际 1000）。报告不全时（单模块 `-m`、`--k8s-only`、刚 `clean`）跳过，不拿不完整的数据判红（见 [1002 条这个数是数出来的，不是记下来的](docs/design/test-case-counts.md)）。

手册里的地址：`python3 scripts/check_runbook_addresses.py` 把 `docs/runbook.md` 里让值班复制粘贴的`127.0.0.1:端口` 和服务的 `server.port` 对一次账——端口必须是某个模块真的在听的那个，路径首段能对上是哪个服务时还得是**那个**服务的（`/stock/…` 配 8031，配成 8011 也是错的）。`[runbook]` 管端点存在与 curl 示例存在、`[k8s-ports]` 管 `containerPort` 与 `server.port`，而手册里的「IP:端口」这两边都不属于，服务端口在第四处被抄了一遍：实测 order-service 听在 8011，手册三处写 8020（全仓库只有这三行有这个数），照着敲拿到 `Connection refused`（见 [手册让你敲的那个端口，服务没在听](docs/design/runbook-addresses.md)）。

告警标签：`python3 scripts/check_alert_label_sources.py` 把「告警规则、看板、Alertmanager 按哪些 label 分组/聚合/抑制」和「谁真的产生这个 label」对一次账——每个 label 名都要能在源码的 tag 注册点、`management.metrics.tags` 或框架内置（`alertname`/`le`/`uri`/`outcome` 等）里找到。label 名写错不会报错：PromQL 照算（等于不按它分组），Alertmanager 照抑制（两侧都缺这个 label 就视为相等）。实测 `application` 在规则、`group_by`、`inhibit_rules`、通知模板四处都写死了，代码里却一次都没注册过——通知永远显示不出是哪个服务，「服务整体 5xx 高」还会抑制所有服务的下游失败告警。确实要引用外部 exporter 带来的 label，写进 `deploy/monitoring/label-waivers.txt`，双向校验（见 [告警按 application 分组，可没有一条指标带它](docs/design/alert-label-sources.md)）。

监控栈镜像版本：`python3 scripts/check_monitoring_images.py` 把 `deploy/monitoring/docker-compose.yml` 当唯一事实源——compose 里每个镜像必须带显式 tag 且不能是 `latest`，仓库里别的文件（`verify.sh` 跑 amtool、`drill.sh` 起演练、`TESTING.md` 教人复核）引用同一个镜像时 tag 必须一致。脚本自己用 `scripts/monitoring_image.sh <服务>` 从 compose 读，不写死；写死的话 compose 一升级，`amtool check-config` 校验的就成了旧版本的行为，新字段假红、废弃字段假绿，谁都不会发现（见 [升级 compose 里的镜像版本，校验还在用旧的](docs/design/monitoring-image-pins.md)）。

服务名一条链：`python3 scripts/check_service_names.py` 把「一个服务的四个名字」钉在一起——各模块 `application.yml` 的 `spring.application.name`、第 89 件注入的 `application` 指标标签（去 `spring-cloud-` 前缀）、`prometheus.yml` 里的 `job_name`、规则/看板/`*.test.yml` 里 `job="…"` 与 `application="…"` 的字面值，外加每个 job 的 target 端口必须是那个服务自己的 `server.port`。改一处另外几处都不报错：改名后看板按 job 筛还有数、告警按 application 分组落到另一个词上；`job_name` 拼错则 `job="order-service"` 的过滤永远空，告警永不触发；端口写错只有 target 是 down，规则语法与挂载全绿；用例里写 `spring-cloud-order-service` 这种真机不会出现的标签值，规则一加过滤就假绿（见 [一个服务有四个名字](docs/design/service-name-chain.md)）。

监控栈内部接线：`python3 scripts/check_monitoring_wiring.py` 把「容器内监听的端口」这一个事实与三处消费者钉在一起——compose 的 `ports:` 右侧（容器端口）、`prometheus.yml` 的 `alerting.alertmanagers.targets`（`alertmanager:9093`）、Grafana 数据源 `url`（`http://prometheus:9090`）。谁给 Alertmanager 加一句 `--web.listen-address=:9095`，`alertmanager:9093` 就连不上，而 `[prometheus]` 的规则语法、`[monitoring-mount]` 的挂载、`[alertmanager]` 的 amtool 校验全是绿的，`/api/v1/alertmanagers` 里甚至照样显示 active（实测容器内按 9093 连是 `Connection refused`，改 9095 才 `OK`）。另外它还守一条 Linux 才踩的坑：`prometheus.yml` 的 7 个 target 全指 `host.docker.internal`，compose 少了 `extra_hosts` 映射，macOS 上本地跑一切正常、Linux 上 7 个 target 一起 down（见 [告警发不出去，界面上看不出来](docs/design/monitoring-wiring.md)）。

promtool 用例的 `eval_time`：`python3 scripts/check_rule_test_times.py` 把「等多久才 firing」这一份事实的两端钉在一起——规则里的 `for:` 和测试里的 `eval_time`。`exp_alerts: []` 配上落在 `for` 之前的 `eval_time`（比如 `for: 30m` 写 `eval_time: 15m`）在数学上恒真：那一刻告警必然还在 PENDING，跟输入数据长什么样无关，把 expr 改成 `vector(1)` 也照样通过。本仓 `stock-reconcile-failed.test.yml` 就这么写了很久，注释说「只过 10 分钟不许报（滚动重启的窗口）」，实际同一份数据在 36 分钟时确实 firing。另一条更静默：空断言挂到写错的 `alertname` 上，promtool 照样 `SUCCESS`（期望空、实际空），改规则名时测试没跟上就是这么消失的（见 [这条断言永远为真](docs/design/rule-test-times.md)）。

值班手册里的告警节奏：`python3 scripts/check_alert_routing.py` 对的是 `docs/runbook.md` 第 8 节那几句——「分组按 `alertname + application`」「`critical` 走另一条路由（10s 后发、每小时重提）」「warning 是 30s 后发、每 4 小时重提」，以及第 9 节的「默认 30 分钟、最长 4 小时」。这些是 `alertmanager.yml` 的 `group_by` / `group_wait` / `repeat_interval` 和 `silence.sh` 的 `MAX_SECONDS` 的人话版：把 warning 的 `repeat_interval` 从 `4h` 调到 `12h`（「太吵了」最常见的处理），手册还写着「每 4 小时重提」，值班看见响了两小时的告警会以为「再过两小时还会再提」；反方向更险——以为「没再提就是已经恢复了」。句式被删也会红（不是静默跳过），因为「手册里没写」和「写了但对不上」一样危险（见 [手册写 4 小时，配置是 12 小时](docs/design/alert-routing-constants.md)）。

回填 Job 的 SQL：`python3 scripts/check_backfill_sql.py` 把 `deploy/kubernetes/45-point-backfill.yaml` 里那段 `INSERT INTO point_lot(…)` 与 `docs/sql/point.sql` 的建表语句对起来。这段 SQL 只在**上线时手动跑一次**（`backoffLimit: 0`，失败就停），而 `[k8s]` 只做清单结构校验和客户端 dry-run、看不懂 SQL 语义——有人给 `point_lot` 加一个 `NOT NULL` 列，回填就会在集群里炸掉而 CI 全绿。实测：加上 `lot_no VARCHAR(32) NOT NULL` 后真跑这段 SQL，MySQL 报 `ERROR 1364 (HY000) at line 2: Field 'lot_no' doesn't have a default value`、退出码 1；去掉那一列再跑，退出码 0 且 `point_lot` 多出一行 `remaining=100`（见 [回填 SQL 只在集群里跑一次](docs/design/backfill-sql-columns.md)）。

抑制规则兜多大：`python3 scripts/check_inhibit_scope.py` 判 `alertmanager.yml` 的 `inhibit_rules` 到底罩住了几条告警。原来那条写的是 `target_matchers: ['severity=~"warning|critical"']`——注释说「就别再报同一服务的单条下游失败」，matcher 却把这台机器上**全部 45 条**告警一起兜住：服务 5xx 的那十分钟，库存账不平、积分过期停摆、发布冒烟没过一条都不发。`amtool check-config` 不管这件事，matcher 只要能编译就过。现在改成`alertname=~"AthenaGateway.+"` 显式列举，只让网关那四条让位（见 [抑制规则兜多大](docs/design/inhibit-scope.md)）。

手册里的端点与方法：`python3 scripts/check_runbook_methods.py` 把 `docs/runbook.md` 里那些「第一眼看什么」与代码里的映射对起来。手册的写法是散文里的反引号（`` `GET /alert/notify/retries?status=pending` ``）和 `curl`（`curl -s -X POST '…/alert/notify/retries/12/replay'`），代码是 `@GetMapping` / `@PostMapping`，中间没有编译器、没有测试、没有任何一步会把它们放在一起看。三个方向都会把人带偏：路径写错回到 `404`、方法写错回到 `405`（浏览器直接开 URL 是 GET，这是最容易踩的）、端口写错同样 `404`——端口和路径各自都对，拼起来不对。`[runbook]` 只判了「端口 ↔ `server.port`」与「`/actuator/<id>` ↔ `@Endpoint`」两件事，两者之间这一层没人接。`/actuator/<id>` 的方法也不归它管：把 `point-expiry` 的 `@WriteOperation` 改成 `@ReadOperation`，手册里的 `POST` 就变成 `405`。本仓实测零条不一致，改坏的三个方向各精确报出 2 / 3 / 3 条（见 [手册里的端点，代码里还有没有](docs/design/runbook-endpoints.md)）。

文档里教人敲的脚本参数：`python3 scripts/check_script_flags.py` 把文档里 `scripts/` 下的 `.sh` / `.py` 后面跟的参数，与脚本自己 `case` 分支（或 `add_argument`）里声明的那份对起来。原来 `docs/design/release-fast-rollback-hint.md` 写的是 `scripts/release.sh` 的 `--selfcheck`，脚本只认 `--self-check`——少一个连字符就落进 `*) die_usage "未知参数：$1"`：实测 `--selfcheck` 打印一行「未知参数」、**一个剧本都没跑**、退出码 2，而正字跑的是 35 个剧本、全绿退出码 0。这类错两边都不会响，`shellcheck` 也只看脚本自己，不看有没有哪份 Markdown 在教一个它不认的参数（见 [文档里教人敲的参数，脚本还认不认](docs/design/script-flag-drift.md)）。

管理端点要两把锁：`python3 scripts/check_actuator_endpoints.py` 把「代码里有 `@Endpoint(id=...)`」「配置的 `management.endpoints.web.exposure.include` 放行了它」「手册让值班 `curl` 它」三处对一次账。Spring Boot 只要显式写了 `include`，没列出的端点就不注册路由——回来的是 `404`，和「端点根本不存在」一个字都不差；而仓库默认配置（`athena-common-web` 的 `athena-common.yml`）只放行 `health,info,metrics,prometheus`。实测网关：默认起服务 `GET /actuator/gateway-routes` → `404`，加上 `--management.endpoints.web.exposure.include=...,gateway-routes` 重起 → `200`。`scripts/drill.sh` 是自己起服务时按段传 `MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE` 才跑得通的，而手册第 6.1 节写的是「下面的命令就是 drill.sh 实际执行的命令」，只抄了 `curl`、没抄那个前提。顺带管住两件事：表格标了 `GET/POST` 的端点，6.1 节必须有可复制的写操作示例；写操作必须带 `Content-Type`（缺了 Spring Boot 4 直接 `415`）（见 [管理端点：装了、放行了、手册也没骗人](docs/design/actuator-exposure.md)）。

表名要对得上建表脚本：`python3 scripts/check_sql_tables.py` 把「代码里写的表名」（Java 字符串字面里的 `FROM / INTO / UPDATE / JOIN`、`mapper/*.xml` 里的同一批关键字、`@TableName("...")` 注解）与「`docs/sql/**/*.sql` 里 `CREATE TABLE` 出来的表」对一次账。表名写错的服务照样能启动——`mapper-locations` 解析 XML 不报错，要等第一次真的查到它才 `Table ... doesn't exist`，而归档、定时任务这类路径可能几天都不被调用。本仓就出过一次：`athena-component-mybatis-plus` 里躺着一整套第三方 demo，`UserMapper.xml` 的 7 条语句全指向 `user`，而仓库的建表脚本只有 `sys_user`，列名也对不上；`mapper-locations` 默认是 `classpath*:/mapper/**/*.xml`，所以依赖这个组件的五个服务都在加载它。豁免走 `docs/sql/sql-table-waivers.txt`（一行「表名 原因」），双向校验——登记的表后来又建了会报「豁免过期」（见 [代码里写死的表名，建表脚本里有没有](docs/design/sql-table-names.md)）。

演练段名只有一处名单：`python3 scripts/check_drill_segments.py` 判 `scripts/drill.sh` 的 `ALL_DRILLS` 与文档里教人敲的段名对得上。此前九个段名在同一个文件里抄三遍（用法注释、默认全跑数组、`case` 分发），文档里还有第四处；最坏的一种是默认数组漏段——`./scripts/drill.sh` 少跑一段，退出码仍是 0，人以为「全跑全绿」。现在段名只留 `ALL_DRILLS`，默认全跑展开它、`--help` 逐行打印它，`case` 分发整张删掉（段名到函数名是 `-` 换 `_` 的机械映射，用 `declare -F` 判函数在不在，写错仍是「未知演练」+ 退出 2）；门禁守的是消不掉的那份重复——文档里的段名必须在 `ALL_DRILLS` 里，段数计数要对得上，脚本注释里不许再写死段数。顺带记一个 bash 坑：`echo "未知演练：$drill（…）"` 里全角括号紧邻变量名会把变量名吞成 `drill（`，`set -u` 下直接 `unbound variable`，得写成 `${drill}`（见 [演练段名：四处抄同一份名单](docs/design/drill-segments.md)）。

结构体检期望的约束/索引，老库得有升级路径：`python3 scripts/check_upgrade_sql.py` 把三处对一次账——代码里 `ALTER TABLE ... ADD CONSTRAINT|KEY` 的字面量（`StockSchemaCheck` / `ReleaseSchemaCheck` / `OrderKindAudit` 期望的那些）、基线建表脚本、`docs/sql/upgrade/*.sql` 升级脚本。体检组件会在启动时告诉你「这条 DDL 还没跑」，但此前 `upgrade/` 只覆盖 8 条里的 3 条——剩下 5 条老库只能抄启动日志，抄错一个索引列顺序，体检继续报 MISSING，库里多一条半残索引。现在补齐一份幂等脚本（`information_schema` 判存 + `PREPARE`），门禁两个方向都守：代码期望的必须在两侧都有，`upgrade/` 里的也必须是代码检查过的对象，且每条 `ALTER` 都要有判存外壳（MySQL 8 不支持 `ADD INDEX IF NOT EXISTS`，重跑就 1061）。

发布脚本认的服务名有名单：`python3 scripts/check_release_services.py` 把 `scripts/release.sh` 的 `KNOWN_SERVICES`、各模块的 `spring.application.name`、清单里的 Deployment 三处对一次账。此前脚本里没有这份名单——`--application order-servic`（少一个 `e`）不报错，一路建静默、写单子、上报一条不属于任何服务的 `smoke_ok`，面板上多一行而真服务停在上一轮；`--status --services order-servic` 只说「算不出（读不到）」，与「服务挂了」长得一样。Deployment 名原来靠 `${APPLICATION%-service}` 现推，对 `eureka-server` / `admin-server` 会推出 `athena-eureka-server` / `athena-admin-server`（清单里叫 `athena-eureka` / `athena-admin`）。现在名字只有一张表、认不出就退出 2 并列出认的 9 个，门禁两个方向都守（表里每行都要在配置与清单里找得到，清单里每个 Deployment 也都要有人指向）。

名单住在 `scripts/service-names.txt`（一行「服务名 Deployment名」），`release.sh` 与 `silence.sh` 都读它：静默按 `application` 精确匹配，名字拼错时 Alertmanager 照样收下这条 matcher，`silence.sh start order-servic` 打印「静默已生效」并退出 0，而它一条告警都匹配不到——发布窗口里真告警全响，值班却以为压住了。现在三个入口（`start` / `status` / `stop`）都在发请求之前认名字，认不出退出 2 并列出 9 个规范名；门禁同时守住「两个脚本读同一个文件」与「读了要在每个入口校验」，脚本里再内联一份副本会红。

容器要自己报得出来是谁起的：`python3 scripts/check_container_labels.py` 把「`docker run` 时打的 label」和「清的时候按什么过滤」对一次账。本仓口径是 `io.jxf.project=jxf-cloud`——Java 侧 Testcontainers 全部 `.withLabel(...)`、`verify.sh` 的 `OWN_TC_LABEL` 也认这个值，但 shell 侧的容器一直只靠**名字前缀**认：`drill.sh` 的三个容器与 CI 的 `gateway-ci` 都没打过 label。实测两个容器同时在跑，`docker ps -aq --filter label=io.jxf.project=jxf-cloud` 只出来 1 个；按本仓口径清完，那个没打 label 的还活着，只能靠名字删——演练被 `kill -9`、机器重启、或者换个人接手（他不知道上一轮起过什么名字），那三个容器就留在 18401 / 19092 / 19094 上，按本仓口径看不见、按名字想不起来。现在 `drill.sh` 的三个 `docker run` 都带 `--label`（`io.jxf.project` + `io.jxf.role=drill`），`cleanup()` 先按 label 收再按名字兜底；CI 的 `gateway-ci` 带 `role=ci-smoke`，三处收尾各补一行 label 兜底。门禁四条：长驻容器（不是 `--rm`）必须带本仓 label；`io.jxf.project=` 的字面值必须等于 `verify.sh` 的 `OWN_TC_LABEL`（两处各写一份就会漂）；`cleanup()` 必须按 label 过滤过；workflow 起了长驻容器就得有 label 兜底删除（见 [容器属于谁：起的时候没打 label，清的时候只认 label](docs/design/container-own-label.md)）。

告警里的手册链接也得对得上：`python3 scripts/check_runbook_links.py` 把「规则里的 `runbook_url`」「promtool 用例里抄的那一份」「`docs/runbook.md` 的锚点」「`maven.yml` 的 CI 触发分支」「README badge 的分支」五处对一次账。这个 URL 是一枚完整地址（`blob/<分支>/docs/runbook.md#alert-<小写告警名>`），仓库、分支、锚点三件事都只在仓库外面成立，所以只能核对「几处写的是同一个值」。实测把 62 处 `blob/2025.1.x/` 与 badge 一起改成远端不存在的 `2025.2.x`：promtool 十个用例文件全 `SUCCESS`、七个监控门禁全 OK——而值班点开告警正文里的链接是 404，换开发分支时 CI 也不在新分支上跑。门禁七条：锚点必须等于 `alert-` + 小写告警名（复制隔壁那条忘改时，点进去看到的是另一条告警的处置步骤）；锚点必须在手册里有 `<a id>`、反向手册里不许留孤儿锚点；全仓 blob URL 必须是同一组 owner/repo/分支且 owner/repo 等于 `origin`；那条分支必须在 CI 触发列表里；`on.push.branches` 与 `on.pull_request.branches` 必须是同一个列表；badge 盯的分支必须是同一条；用例里抄的那枚 URL 必须与规则逐字一致（见 [告警里的手册链接：分支名写在 62 个 URL 里，仓库里没有一处权威](docs/design/runbook-link-branch.md)）。

日志策略不许一半在 yml、一半在自带的 XML 里：`python3 scripts/check_logback_config.py` 把 `logging.file.name`（说文件写哪儿）与 classpath 上的 `logback.xml`（一出现就决定 root 挂哪些 appender）对一次账。`order-service` 与 `user-service` 各带了一份 53 / 54 行的 skywalking 示例：它先 `include` Boot 的 `base.xml`（那份里已经有挂了 `CONSOLE` + `FILE` 的 `<root>`），随后又声明自己的 `<root>`（挂 `grpc-log` + `stdout`）——logback 里多次出现的 `<root>` 是**追加**不是替换。实测（order 的真实 classpath + Boot 4.0.10 的 `LogbackLoggingSystem`，`logging.file.name=/tmp/x/app.log`）：有这份 XML 时 root 上 4 个 appender（`CONSOLE`、`FILE`、`grpc-log`、`stdout`），一条 `info` 在 stdout 出现**两行**；删掉后 2 个（`CONSOLE`、`FILE`）、一行。两个场景文件都是 107 字节，所以 `logging.file.name` 没失效，翻倍的是 stdout——恰好是容器和 k8s 唯一采集的那一路。另外那两处 `<file>` 硬编码 `/tmp/skywalking-logs/logback/e2e-service-provider.log`（与本仓任何服务都不对），只挂在无人取用的 `fileLogger` 上。门禁五条：声明了 `logging.file.name` 的模块不得同时自带 `logback*.xml`；自带 XML 的 `<file>` 必须含 `${`；`<root>` 的 `appender-ref` 必须在文件或 include 的 base.xml 里有定义；不带点的 `<logger name>` 必须被 `LoggerFactory.getLogger("…")` 取用；文件名 stem 必须等于 `spring.application.name`（见 [控制台每行日志写两遍](docs/design/logback-double-console.md)）。

配置键也得有人读：`python3 scripts/check_config_keys.py` 把「`application*.yml` 里写的 `athena.*` 键」与「代码里读它的地方」对一次账。`@ConfigurationProperties` 默认 `ignoreUnknownFields = true`，键名敲错一个字母、重构时改了字段名、复制时少改一层——**不报错也不警告**，绑定器直接跳过、字段留着类里的默认值。实测（order 的真实 classpath，`Binder` 直接加载它的 `application.yml`，`athena.order.reconcile` 绑到 `OrderReconcileProperties`）：键名对、值 999 → `batchSize=999`；键名写成 `batchsizee`、值 999 → `batchSize=200`，第二行没有任何输出、没有异常。门禁两条：`athena.*` 的每个叶子键必须被四种读点之一命中（`@ConfigurationProperties` 的字段链——嵌套内部类按字段类型往下走、kebab 与 camel 互认；`@ConditionalOnProperty` 组合出的键；`@Value("${…}")`；`Environment.getProperty(…)`），`@ConfigurationProperties` 的前缀必须以 `athena.` 开头。读数是 55 个键、读点 21 / 33 / 8 / 7（Properties 前缀 / 条件开关 / `@Value` / `Environment`），判据一报 0 条、判据二报 1 条（`gateway.auth`），顺手把它收拢成 `athena.gateway.auth`（见 [配置键写错一个字母，什么都不报](docs/design/config-key-read-points.md)）。

路由前缀与控制器前缀也得对得上：`python3 scripts/check_gateway_route_prefix.py` 拿网关的 `Path=/X/**` 去目标服务的控制器里找以 `/X` 开头的「类级 + 方法级」拼接路径。网关不剥前缀，路径原样转给下游，所以两边必须逐字一致——本仓四条路由里 order / stock / point 的控制器自己就映射在 `/order`、`/stock`、`/point` 上，只有 user 没对：`AuthController` 只映射 `/login`，`POST /user/login` 经网关必 404。收口方式是给控制器补类级 `@RequestMapping("/user")`（与另外三个服务同一个口径），不是给路由加 `StripPrefix`（那会把另外三个打坏）（见 [网关把 `/user/login` 原样转给下游](docs/design/gateway-route-prefix.md)）。

Java 基线：`python3 scripts/check_java_baseline.py` 对三处「用哪个 Java」——`pom.xml` 的 `<java.version>`、CI 的 `setup-java java-version`、`Dockerfile` 运行阶段的 `FROM eclipse-temurin:<major>-jre`。只拦「低」：运行时镜像的 JRE 比编译基线低时，`mvn install` 与 `docker build` 都全绿，容器起来第一行才是 `UnsupportedClassVersionError`（实测 JDK 25 编出的 jar 丢进 `eclipse-temurin:21-jre`：`class file version 69.0 ... up to 65.0`），而 CI 里没人 run 过它（见 [三处写着用哪个 Java，只有一处会让容器起不来](docs/design/java-baseline.md)）。

监控栈挂载：`python3 scripts/check_monitoring_mounts.py` 把「配置文件说要读的容器内路径」和「compose 实际挂进去的位置」对一次账——`prometheus.yml` 的 `rule_files`、`alertmanager.yml` 的 `templates`、Grafana 的 `provider.yml` 里 `options.path`、各服务 `--config.file`，都要被某个 volume 覆盖到。实测 `prometheus.yml` 写着 `rule_files: rules/*.yml`，compose 却只挂了 `prometheus.yml` 这一个文件：容器里没有 `rules` 目录，glob 一个都没匹配到，而 Prometheus 对此既不报错也不告警——进程正常、`promtool check config` 在宿主机视角 SUCCESS、`/api/v1/rules` 返回空数组，45 条告警规则一条都没生效（见 [规则文件都在，可 Prometheus 一条都没加载](docs/design/prometheus-rules-mount.md)）。

配置变量：`python3 scripts/check_k8s_vars.py` 把「服务从环境变量里读什么」和「清单给了什么」对一次账——没有默认值又没人给的变量会让 Pod 起不来；默认值指向 `localhost` 的是集群里确定错的；Deployment 的 `env` 与它 `envFrom` 的 ConfigMap/Secret 同名 key 并存时，共享那份对它静默失效。确实不需要的写进 `deploy/kubernetes/vars-waivers.txt` 说明原因（见 [服务读的变量，清单得真的给](docs/design/k8s-env-vars.md)）。

门禁有没有人在跑：`python3 scripts/check_gate_wiring.py` 把 `scripts/` 下的门禁清单和两个执行入口（本地 `scripts/verify.sh`、CI `.github/workflows/maven.yml`）对一次账。没人调用的门禁和没写过一样，差别只是报错时还多一层「CI 全绿」——实测 CI 就比本地少 4 个。CI 上确实跑不了的写进 `scripts/ci-skip.txt` 说明原因，清单双向校验（见 [写出来的门禁，两个入口都得真的调用它](docs/design/gate-wiring.md)）。

镜像 tag 与拉取策略：清单里的 tag 是 `1.0.0-SNAPSHOT`（可变），必须配 `imagePullPolicy: Always`。kubelet 判断要不要拉镜像只看节点本地有没有这个 tag 字符串、不看 digest，写成 `IfNotPresent` 的话重新 push 同一个 tag 后 Pod 重建仍用旧镜像——发布一路成功，跑的却是上一版。`python3 scripts/check_k8s_images.py` 校验三件事：每个容器有显式 tag、`athena/` 镜像的 tag 与 `pom.xml` 版本一致、可变 tag 配了 `Always`（见 [发布成功了，跑的还是上一版](docs/design/k8s-image-tags.md)）。

容器不以 root 跑：根 `Dockerfile` 里 `USER app` 是承诺，清单里 `runAsNonRoot: true` 才是强制——没有它，镜像哪天变回 root，Pod 照样起、照样全绿。`python3 scripts/check_k8s_security.py` 要求每个容器逐项表态：不提权（`allowPrivilegeEscalation: false`）、`capabilities.drop: ALL`、`seccompProfile: RuntimeDefault`；本地镜像还要求 `runAsUser` 等于 `Dockerfile` 里 `useradd --uid` 的号码（现在是 `10001`）。外部镜像（回填 Job 用的 `mysql:8.4`）的 `runAsNonRoot` 豁免写进 `deploy/kubernetes/security-waivers.txt`，清单双向校验（见 [容器不以 root 跑，清单里得有人强迫](docs/design/k8s-security.md)）。

根文件系统只读：上一条把容器的身份收紧了，这一条收的是它能写哪儿——`readOnlyRootFilesystem: true` 之后镜像层在运行期不可写，被注入的进程没法往 `/app` 里塞 jar 或改配置。代价是每一处需要写的路径都得显式挂出来：10 个容器都挂 `emptyDir` 到 `/tmp`（否则 `java.io.tmpdir` 没有地方落文件），写日志文件的 5 个服务（user / order / stock / point / api-docs）再挂一个 `emptyDir` 到 `LOG_PATH`，并给 pod 加 `fsGroup: 10001`——`emptyDir` 的属组由 `fsGroup` 定，不写它就是 `root:root`，容器以 `10001` 跑会 `Permission denied`。`python3 scripts/check_k8s_security.py` 在这三处逐条查：只读根必须为 `true`、`/tmp` 必须挂 `emptyDir`、写日志的服务日志目录必须是 `emptyDir` 且 `fsGroup` 等于 `Dockerfile` 的 UID（见 [根文件系统只读，容器能写到哪儿得逐处指明](docs/design/k8s-readonly-root.md)）。

namespace 的档位：前面几条都是「清单自己写对了」，还差一句「谁在拦」——`deploy/kubernetes/00-namespace.yaml` 打了 `pod-security.kubernetes.io/enforce: restricted`，任何 apply 的 Pod 不满足 restricted 档位就被 apiserver 直接拒，进不了调度。为过这一档，9 个 Deployment 容器补了 `runAsGroup: 10001`（与 `runAsUser` 同值，否则主组落到镜像默认值），回填 Job 从「`runAsNonRoot` 登记豁免」收成真写 `runAsNonRoot: true` + `runAsUser/runAsGroup: 999`（`mysql:8.4` 里的 mysql 用户，已实测以 999 跑回填脚本可行），`security-waivers.txt` 现在是空的。`python3 scripts/check_k8s_security.py` 另查四件事：namespace 档位是 `restricted`、每个容器的 `runAsGroup` 等于 `runAsUser` 且非 0、卷类型在 restricted 白名单里、没有 `privileged` / `hostNetwork` / `hostPID` / `hostIPC` / `hostPath`（见 [restricted 档位：让 apiserver 在 apply 时就拦](docs/design/pod-security-restricted.md)）。

发布多久算失败：`python3 scripts/check_k8s_rollout.py` 把清单的 `progressDeadlineSeconds` 与 `release.sh` 的默认 `TIMEOUT` 对一次账——脚本等 `rollout status --timeout=300s`，清单不写 `progressDeadlineSeconds` 就走 k8s 默认的 600 秒，于是脚本先认输、打印一句 `timed out waiting for the condition`（不知道卡在哪），而集群仍在滚到 600 秒才标 `ProgressDeadlineExceeded`；脚本若已去回滚，两个动作就在改同一组 Pod。判据：每个 Deployment 显式写 `progressDeadlineSeconds`（240，**小于**脚本超时，让 k8s 先判、脚本才拿得到原因）、`minReadySeconds: 10`（readiness 只证明这一秒能应答，默认 0 意味着 Pod 一 Ready 旧的就删）、`strategy` 显式 `RollingUpdate` + `maxUnavailable: 0` + `maxSurge: 1`（9 个都是单副本，今天靠默认值算出来恰好是先起新再删旧，不是有人定的）。Job 不在范围内。

停机窗口：`terminationGracePeriodSeconds: 40` 与各服务 `spring.lifecycle.timeout-per-shutdown-phase: 20s` 必须配套——SIGTERM 之后 k8s 只等 40s 就 SIGKILL，Spring 只有在 `server.shutdown: graceful` 时才等在途请求，停机窗比 grace 长就会被切断。`python3 scripts/check_k8s_shutdown.py` 校验三件事：`server.shutdown` 是 `graceful`、停机窗显式声明（不吃 Spring 默认 30s）、grace ≥ 停机窗 + 10s 余量（留给 endpoint 摘除传播）。它读的是 `application.yml` 加上它 import 的 `athena-common.yml`，所以改公共配置会让受影响的四个服务一起报（见 [停机那 40 秒里到底发生了什么](docs/design/k8s-shutdown.md)）。

探针语义：`liveness` 决定「要不要重启」，只能看进程自身；`readiness` 决定「要不要摘流量」，有库的服务必须看 `db`。`python3 scripts/check_health_groups.py` 校验四件事：有 `spring.datasource` 的模块 readiness 含 `db`、liveness 不含数据存储/消息类指示器、清单探针路径与组名一致、探针依赖的 `health` 端点确实被 expose。它读的是 `application.yml` 加上它 import 的 `athena-common.yml`，所以改公共配置会让受影响的四个服务一起报（见 [liveness 与 readiness 看着对称，语义正好相反](docs/design/health-groups.md)）。

清单外的主机名：ConfigMap 里 `DB_HOST: athena-mysql`、`SEATA_SERVER_ADDR: athena-seata:8091` 这些名字，必须对应清单里的 Service，或登记在 `deploy/kubernetes/external-services.txt`。`kubectl apply` 不检查跨对象引用，写一个不存在的名字照样 apply 成功，然后 Pod 永远连不上它。`python3 scripts/check_k8s_endpoints.py` 双向比：配置值指向的名字要么在清单里、要么登记过，登记过的名字一旦清单里已有同名 Service 就报「登记悬空」。注意 `athena-seata` 是 seata 的 TC（order/point/stock），不是可选的兼容地址（见 [清单里写的那些名字，一半不在清单里](docs/design/k8s-endpoints.md)）。

分布式事务默认关闭，开关和地址分开写：清单不含 seata-server，而 seata 的 `globalTransactionScanner` 是启动期 bean，连不上 TC 会让 Pod CrashLoop（不是「起来后事务不可用」）。`application.yml`（order/point/stock 三份逐字一致）用 `seata.enabled: ${SEATA_ENABLED:false}` 显式表态并给出 `file` 注册 + `grouplist` 直连，`application-k8s.yml` **只覆盖地址**（`athena-seata:8091`）——同一个事实不写两遍。要开启就在清单里同时给 `SEATA_ENABLED: "true"` 和真实的 `SEATA_SERVER_ADDR`。顺带两个坑：原来那条 `registry.type: nacos` 用的是 `${NACOS_ADDR}`，而 nacos 客户端根本没在 classpath 里（`NoClassDefFoundError: NacosFactory`），这条路在 dev 也从未通过；那个 `seata` profile 里的 `logging.level.io.seata` 还是旧包名，从来没生效过（见 [连不上 TC 不是「事务降级」，是 Pod 起不来](docs/design/k8s-seata.md)、[同一段 seata 配置，三份文件各写一遍](docs/design/seata-config.md)）。

$(statefulset name)-$(ordinal)

$(service name).$(namespace).svc.cluster.local

namespace: default

statefulset name: eureka-server

headless service name: eureka-server-headless

service name: eureka-server

eureka-server-0.eureka-server-headless.default.svc.cluster.local

eureka-server-1.eureka-server-headless.default.svc.cluster.local

eureka-server-2.eureka-server-headless.default.svc.cluster.local


KubeSphere 创建工作负载时指定环境变量

JAVA_OPTS

-spring.profiles.active=k8s


node ip:

192.168.66.131

eureka server:

http://192.168.66.131:32372/

http://192.168.66.131:32372/hello


micro-service1:

http://192.168.66.131:31561/getName

gateway:

http://192.168.66.131:30456/service1/getName

## Memory Analyzer (MAT)

解决高版本低JDK无法启动问题

cmd窗口执行:

set PATH=E:\Java\jdk-17.0.1\bin

.\MemoryAnalyzer.exe

### Feign拦截器

1. 编写拦截器

com.spring.cloud.common.interceptor.FeignRequestInterceptor

2. 在user-service中配置Feign调用拦截器

```yaml
feign:
  client:
    config:
      default: # 对所有服务的feign调用有效
        requestInterceptors:
          - com.spring.cloud.common.interceptor.FeignRequestInterceptor
#      spring-cloud-order-service: # 针对特定服务的feign调用有效
#        requestInterceptors:
#          - com.spring.cloud.common.interceptor.FeignRequestInterceptor

```

在user-service中通过feign调用order-server时，发起的请求都会被该拦截器拦截

3. 在order-service中配置请求拦截器

com.spring.cloud.common.interceptor.FeignAuthInterceptor

该拦截器通过WebMvcConfig配置，相当于web请求拦截器

其它服务对order-service服务发起的调用，包括通过feign发起的，请求都会被该拦截器拦截
