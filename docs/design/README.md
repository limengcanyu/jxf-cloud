# 组件设计文档索引

本轮梳理的六件能力都遵循同一个套路：**一个 jar 引入即生效 → 注解声明式使用 → 失败策略显式（fail-open / fail-closed）→ 统一 `Result` 报错 → 集成测试跑真实中间件**。本页只做索引与横向对照，细节看各篇。

| 能力 | 模块 | 使用方式 | 配置前缀 | 依赖中间件 | 失败策略 | 报错 |
| --- | --- | --- | --- | --- | --- | --- |
| 接口幂等 | `components/athena-component-idempotent` | `@Idempotent(key=..., type=PARAM\|TOKEN)` | `athena.idempotent` | Redis | fail-closed（拿不到 Redis 就拒绝） | 409 |
| 接口限流 | `components/athena-component-ratelimit` | `@RateLimit(permits=..., burst=..., key=...)` | `athena.ratelimit` | Redis | fail-open（Redis 异常放行） | 429 |
| 熔断降级（默认） | `components/athena-component-circuitbreaker` | `@FeignClient(fallbackFactory=...)` / `ResultFallbackFactory` | `athena.circuitbreaker` | 无 | 快速失败 | 503 / 504 |
| 熔断降级（可选） | `extensions/athena-component-circuitbreaker-sentinel` | 同上，规则静态注册 | `athena.circuitbreaker` | 无 | 快速失败 | 503 / 504 |
| 可靠消息 | `components/athena-component-reliable-message` | `MessagePublisher.publish(...)` 与业务事务同库；死信走 `/actuator/outbox` 重投 | `athena.reliable-message` | 关系库（outbox 表） | 至少一次投递 + 消费去重 | 业务不感知 |
| 可靠消息 × Kafka | `components/athena-component-reliable-message-kafka` | 引入即在，发送侧顶掉日志投递；消费侧 `listener.onMessage(record, handlerName, handler)` | `athena.reliable-message.kafka` | Kafka + 关系库 | 阻塞等 ack，失败进 outbox 退避；消费异常 rethrow | 业务不感知 |
| 网关限流 | `platform/athena-gateway` | 全局过滤器，路由自动生效 | `athena.gateway.ratelimit` | Redis | fail-open | 429 + `Retry-After` |
| 订单事件消费（通知示例） | `monitor/athena-alert-service` | `@KafkaListener` + `listener.onMessage(record, handlerName, handler)` | `alert.order-consumer` | Kafka + 关系库（去重表） | 异常 rethrow，重试 3 次后丢弃 | 业务不感知 |
| 订单事件消费（账务） | `services/athena-point-service` | 同上；入账走 `PointService.creditOnce` | `point.order-consumer` | Kafka + 关系库（去重表 + 积分流水） | 异常 rethrow，靠流水唯一键幂等 | 业务不感知 |
| 积分对账 | `services/athena-point-service` | `athena.point.reconcile.enabled=true` 后定时跑，只读比对 | `athena.point.reconcile` | 关系库（两条聚合 SQL） | 单轮异常只记日志，不自动修复 | 不一致走 ERROR 日志 + Prometheus 告警 |
| 人工调账 | `services/athena-point-service` | `POST /point/adjust`，`athena.point.adjust.enabled=true` 才装配 | `athena.point.adjust` | 关系库（`point_adjust` 审计） | `adjustNo` 幂等；COMPENSATE 动两边、REPAIR 只改余额 | 400 / 409 |
| 调账记录查询 | `services/athena-point-service` | `GET /point/adjust`，与调账共用开关 | 同上 | 关系库（`idx_point_code_id` 键集分页） | 只读，`limit + 1` 判 `hasMore` | 400 |
| 积分扣减 | `services/athena-point-service` | `POST /point/deduct`，`athena.point.deduct.enabled=true` 才装配 | `athena.point.deduct` | 关系库（流水 `uk_message_id` + 条件更新） | 唯一键互斥；`count >= ?` 挡超额 | 400 / 409 |
| 积分有效期 | `services/athena-point-service` | 入账同事务建批；扣减消耗批次；`athena.point.expiry.enabled=true` 后定时清理到期批次 | `athena.point.lot` / `athena.point.expiry` | 关系库（`point_lot`：`uk_lot_message` + `ORDER BY expire_at IS NULL, expire_at, id FOR UPDATE`） | 过期流水 `point-expire:<lotId>` 幂等；条件更新挡负余额 | 后台任务，无对外错误码 |
| 库存扣减 | `services/athena-stock-service` | `POST /stock/deduct`（带 `deductNo`，唯一入口；`GET` 版已删，返回 405）；`athena.stock.deduct-archive.enabled=true` 后定时归档 | `athena.stock.deduct-archive` | 关系库（`stock_tbl` + `CHECK count >= 0`，`stock_deduct` + `uk_deduct_no`） | 条件更新 `count >= ?` 挡超卖；唯一键插记录做幂等，撞键即 `applied=false` | 400 / 404 / 405 / 409 |
| 库存账本 | `services/athena-stock-service` | 随 `POST /stock/deduct` 同事务写一行 `OUT`，`ref_no = deductNo` | 无（跟着扣减走） | 关系库（`stock_ledger`：`uk_kind_ref` + 三条 CHECK） | 扣减成功但记账失败则整笔回滚；幂等重放靠 `uk_kind_ref` 不再记 | 不产生新的对外错误码 |
| 库存对账 | `services/athena-stock-service` | `GET /stock/reconciler` 随时可跑；`athena.stock.reconcile.enabled=true` 后定时跑 | `athena.stock.reconcile` | 关系库（四条 SQL：账实、账链、扣减无账、从未记账） | 只读，单轮异常只记日志，不自动修复 | 不一致走 ERROR 日志 + Prometheus 告警 |
| 库存账本归档 | `services/athena-stock-service` | `athena.stock.ledger-archive.enabled=true` 后按 180 天窗口分批删旧账；`GET/POST /actuator/stock-ledger-archive`（另需 `admin.enabled`） | `athena.stock.ledger-archive` | 关系库（`DELETE ... LIMIT` + `NOT IN (SELECT MAX(id) … GROUP BY commodity_code)`） | **每个商品恒留最后一行**：末笔快照是账实对账的基准，删光了久未动过的商品会从「账实一致」掉进「从未记账」；删完仍要跑对账确认四条零误报 | 失败由 `AthenaStockLedgerArchiveFailed` 报出，不设「表增长」告警（商品数涨行数就涨） |
| 订单履约对账 | `services/athena-order-service` | `GET /order/reconciler?limit=&maxId=` 随时可跑；`athena.order.reconcile.enabled=true` 后定时跑 | `athena.order.reconcile` | 跨服务（Feign → `POST /stock/deduct/query`，每批 ≤200 个号） | 只读；**库存查不动时整轮判失败、返回 503 且不产出结论** | 不一致走 ERROR 日志 + Prometheus 告警（`AthenaOrderFulfillmentMismatch` / `AthenaOrderReconcileFailed`） |
| 一圈扫了多少、走了几轮 | `services/athena-order-service` | `GET /order/reconciler` 读数里多 `sweptOrders`/`roundsSinceWrap`/`wraps` | `athena.order.reconcile`（复用） | 进程内存（同游标） | 每轮累加扫过的笔数与轮数，回卷归零；空表回卷不算一圈 | 不查 `COUNT(*)` 报百分比，不加指标与告警 |
| 上一圈是几点跑完的 | `services/athena-order-service` | `GET /order/reconciler` 读数里多 `lastLapAt` | `athena.order.reconcile`（复用） | 进程内存（同游标） | 完整跑完一圈时用最后一轮的 `checkedAt` 写下时刻；空表回卷、失败轮不写 | 不记上一圈的笔数/轮数/不一致数，不加告警与指标 |
| 对账别只盯最新那几百笔 | `services/athena-order-service` | `GET /order/reconciler` 读数里多一个 `sweepFromId` | `athena.order.reconcile`（复用） | 进程内存（游标，重启即空） | 定时轮次带 `maxId` 游标往旧推，`scanned < limit` 或空页就回卷到最新；失败轮与跳过轮不动游标 | 不改端点现查语义，不加指标与告警 |
| 这张单到底扣了没 | `services/athena-order-service` | `GET /order/{id}/deduct` | 无 | 跨服务（Feign → `POST /stock/deduct/query`，只问一个号） | 按 `kind` 先分腿（`POINT` / `null` 不判也不算未扣），再判 `MISSING_DEDUCT` → `COUNT_MISMATCH` → `NOT_LEDGERED` → `DEDUCTED`；库存查不动回 503 不给结论 | 只读、一次一单、不落表不加缓存；不批量、不按 `requestNo` 反查、不自动补扣 |
| 订单的腿不许写歪 | `docs/sql/order.sql`（`services/athena-order-service`） | 建表 DDL 里的 `CONSTRAINT ck_order_kind CHECK (BINARY kind IN ('STOCK','POINT'))` | 无 | 关系库（MySQL 8.0.16+ 的 CHECK） | 写入非法值直接报 3819；`NULL` 按 SQL 语义放行（历史单不受影响） | 不产生对外错误码——只有绕过 service 的写入才会撞；不自动清理脏值 |
| 老库那批写歪的 kind 谁来说 | `services/athena-order-service` | `GET /order/kind-audit` | 无 | 关系库（一条 GROUP BY，带 `BINARY`） | 启动查一次 + 端点随时查：`clean` / `dirty[{kind,rows}]` / `nullRows`；表不存在或查不动 → `UNKNOWN` 且不抛，永不挡启动 | 只读、只查 `kind`；不修数据、不落表、不缓存、不加指标告警、不接进 `release.sh --status` |
| 一个商品现在还有多少 | `services/athena-stock-service` | `GET /stock/balance?commodityCode=` | 无 | 无 | 现货数与账本最新 `balance_after` 一起给，附 `consistent`；与对账第一条同一口径，只是粒度到单商品 | 只读、不做批量、不加缓存与指标；瞬时不一致只 WARN 不告警；不做冻结/预占 |
| 盘亏了只能改库 | `services/athena-stock-service` | `POST /stock/adjust` | 无 | 关系库（`SELECT … FOR UPDATE` + `stock_adjust.uk_adjust_no`） | 按盘点数调：差额入账本 `ADJUST`，`balance_after` 记目标数；`stock_adjust` 留 `operator`/`reason`；盘出来与账面相同就一行不写 | 不做补偿/修复双模式、不做审批与批量、不加指标、不做调整列表端点 |
| 调整凭据没人收尾 | `services/athena-stock-service` | `athena.stock.adjust-archive.enabled=true` 后按 365 天窗口分批删旧凭据；`GET/POST /actuator/stock-adjust-archive`（另需 `admin.enabled`） | `athena.stock.adjust-archive` | 关系库（`stock_adjust` + `idx_created_at`，`DELETE ... LIMIT`） | 凭据是审计材料，窗口（365d）比账本（180d）长：账本被归档后它是唯一能解释「那天为什么动过数」的东西 | 不搬冷表、不做导出、不删账本；不做凭据↔账本对账、不在启动时交叉校验窗口 |
| 归档扫的是全表 | `services/athena-stock-service` | `GET /stock/schema` 多报三条 `idx_created_at`；升级脚本 `docs/sql/upgrade/2026-12-24-archive-index.sql` | 无 | 关系库（`information_schema.STATISTICS`，按索引名认） | `stock_ledger`/`stock_deduct`/`stock_adjust` 的 `created_at` 单列索引逐条报在不在；`EXPLAIN DELETE` 从 `type=ALL` 变 `type=range` | 只读、只报不建；不分区、不改联合索引顺序、不动归档批次参数 |
| 补货没有入口 | `services/athena-stock-service` | `POST /stock/inbound` | 无 | 关系库（`stock_tbl` 原子加、`stock_ledger.uk_kind_ref` 当幂等键） | 带 `inboundNo` 的幂等补货：账本一行 `IN`、`delta=+count`、带余额快照；`ref_no` 统一 `inbound-` 前缀，与开账的 `opening-` 分开 | 不做入库单表、不做批量与红冲、不加指标、不自动建商品行 |
| 超卖那条兜底还在不在 | `services/athena-stock-service` | `GET /stock/schema` | 无 | 关系库（`information_schema.TABLE_CONSTRAINTS`，按约束名认） | 三条 `CHECK`（`chk_stock_count` / `chk_ledger_kind` / `chk_ledger_delta`）逐条报在不在，缺的带可直接粘贴的 `ALTER`；启动查一次只 WARN 不挡启动 | 只读、只查这三条；不自动建约束、不校验表达式、不落表不加指标、不做定时巡检 |
| 跑挂了别再手抄模块名 | `scripts/verify.sh` | `--rerun-failed` 一条命令 | 无 | 无 | 从上一份日志里认出 `FAILURE`/`SKIPPED` 的 `athena-*` 模块，拼成 `-pl :a,:b -am` 复跑 | 不自动复跑，不按用例类名拼 `-Dtest`，不解析 surefire XML，一个没认出来就退 2 |
| 耗时台账带并发数 | `scripts/verify.sh` | `.verify-durations` 每行第三列 | 无 | 无 | 起跑时把 `[preflight]` 抓到的同机构建数写进那一行（`1526 … 1`），事后能回答「那天是不是撞上并发」 | 旧两列行照读，不加表头，不按并发分组统计，不记是哪个仓库 |
| 跑得慢也说一句 | `scripts/verify.sh` | 成功收尾的 `[slow]` 一到两行 | 无 | 无 | 成功全量记进 `.verify-durations`（保留 10 条），这次 ≥ 最近中位数 1.5 倍就提示「同机可能还有别的构建」 | 不改退出码，不记失败轮与单模块，不做趋势统计，不自动调并行度 |
| 跑挂了摘要会说「像抖动」 | `scripts/verify.sh` | 失败摘要里的「顺序敏感」与「这像是同机抖动」两段 | 无 | 无 | 先分类再出话：锁冲突（`Deadlock found` / `Lock wait timeout exceeded` / `CannotAcquireLockException`）归 `lock-order`，否则按连接层指纹归 `flaky`；两段文案与「要不要自动重跑」共用同一份分类 | 只提示不改退出码，不按用例类名硬编码；锁冲突不触发重跑（重跑必绿，绿了也不算证据） |
| 跑批前看看机器上还有谁 | `scripts/verify.sh` | `[preflight]` 一行提示 | 无（不碰运行中的系统） | 无 | 起跑前扫一遍 `ps`，报出同机别的 mvn/surefire 构建（排除自己的祖先链）；只提示不阻塞，`--strict-quiet` 才失败 | 不等待、不加锁、不 kill 别人的构建，不检测内存/CPU |
| 有账没货 | `services/athena-stock-service` | `GET /stock/reconciler` 报告的第五类 `orphanLedger` | `athena.stock.reconcile`（复用） | 无（只读查询） | 账本有、`stock_tbl` 里没有的商品，按商品聚合成一行（行数 + 最新 id），计入 `total` | 不自动清账/补商品行，不逐笔列明细，不加指标与端点 |
| 归档绕开对账指认的行 | `services/athena-stock-service` | 无 | 无 | 无（读一次对账缓存） | 归档每轮开始读最近一个成功轮的 `brokenLinks[].id`，SQL 里 `NOT IN` 让一让；失败轮不清空保护 | 端点写操作回 `protected`，不加 Counter |
| 库存对账失败留痕 | `services/athena-stock-service` | `athena.stock.reconcile.failed` + `AthenaStockReconcileFailed` | 无表 | 一个 Counter（无标签） | 只有调度失败轮记一次：跳过与现查失败都不记 | 不清零 `last.mismatch`，两条告警的读法写进手册 |
| 对账结论留痕（库存） | `services/athena-stock-service` | `GET /stock/reconciler` 默认读最近一轮调度记录，`live=true` 才现查 | 无（跟着对账走） | 进程内存（8 轮环形缓冲 + `tryLock` 挡住并发全表扫描） | 只有调度写；失败轮也留一条（库存侧连 failed 计数都没有，缓存是唯一痕迹） | 读缓存永远 200，现查被锁跳过时回缓存那一轮 |
| 对账结论留痕 | `services/athena-order-service` | `GET /order/reconciler` 默认读最近一轮调度记录，`live=true` 才现查 | 无（跟着对账走） | 进程内存（8 轮环形缓冲） | 只有调度写；失败轮也留一条（`failureMessage`），手工现查不挤掉现场 | 读缓存永远 200（`success=false` 表示上一轮没跑成），现查没结论才是 503 |
| 批次查询 | `services/athena-point-service` | `GET /point/lot` | `athena.point.lot` | 关系库（`idx_point_expire`，与扣减同一排序） | 只读；默认只返回可用批次，`includeExpired=true` 才带过期未清的 | 400 |

对应设计文档：[幂等](idempotency.md)、[限流](ratelimit.md)（含第 10 节网关限流）、[熔断](circuitbreaker.md)（含第 10 节接真实调用链）、[可靠消息](reliable-message.md)（含第 10 节死信重投端点）、[Kafka 桥接](reliable-message-kafka.md)（含第 11 节消费侧指标与告警）、[订单事件消费](order-created-consumer.md)、[积分入账](point-credit-consumer.md)（含[消费链上同一个 messageId 换了账户或金额](point-credit-payload.md)）、[幂等键冲突明细](point-idempotency-conflict.md)（含[明细表的归档](point-conflict-archive.md)、[按幂等键精确查](point-conflict-query-filter.md)、[写入侧指标](point-conflict-metrics.md)）、[流水查询](point-flow-query.md)、[积分对账](point-reconcile.md)、[人工调账](point-adjust.md)（含[审计补 mode 与同一个 adjustNo 换了参数](point-adjust-payload.md)）、[调账记录查询](point-adjust-query.md)、[积分扣减](point-deduct.md)（含[同一个 deductNo 换了账户或数量](point-deduct-payload.md)、[死锁撞在幂等插入上](deduct-deadlock-retry.md)）、[积分有效期](point-expiry.md)、[批次查询](point-lot-query.md)、[库存扣减](stock-deduct.md)（含[同一个 deductNo 换了商品或数量](stock-deduct-payload.md)）、[库存账本](stock-ledger.md)（含账实 / 账链 / 扣减无账 / 从未记账四条对账、[有账没货](stock-orphan-ledger.md)；含[库存对账结论留在内存里](stock-reconciler-last-round.md)、[失败要能自己说话](stock-reconcile-failed.md)）、[一个商品现在还有多少](stock-balance-query.md)、[超卖那条兜底还在不在](stock-schema-check.md)、[补货没有入口](stock-inbound.md)、[盘亏了只能改库](stock-adjust.md)、[调整凭据与账本对账](stock-adjust-ledger-recon.md)、[归档扫的是全表](stock-archive-index.md)、[调整凭据没人收尾](stock-adjust-archive.md)、[库存时间口径](stock-time-zone.md)、[其余服务的时间口径排查](time-zone-audit.md)、[这张单到底扣了没](order-deduct-check.md)、[订单的腿不许写歪](order-kind-check.md)（含[老库那批写歪的 kind 谁来说](order-kind-audit.md)）、[账本保留与归档](stock-ledger-retention.md)（含[归档绕开对账指认的行](stock-ledger-archive-guard.md)）、[订单履约对账](order-fulfillment-reconcile.md)（含[对账结论留在内存里](reconcile-last-round.md)、[对账别只盯最新那几百笔](order-reconcile-sweep.md)（含[一圈扫了多少、走了几轮](order-reconcile-sweep-progress.md)、[上一圈是几点跑完的](order-reconcile-lap-time.md)））、[下单接入库存幂等键](order-stock-deduct.md)、[幂等表归档](stock-deduct-archive.md)（含[管理端点](stock-deduct-archive-endpoint.md)）、[下单入口幂等](order-idempotent.md)（含[幂等键被复用、请求体却变了](order-idempotent-payload.md)）、[下单幂等表归档](order-request-archive.md)（含[管理端点](order-request-archive-endpoint.md)）、[下单拒绝原因计数](order-rejection-metrics.md)、[库存拒绝原因计数](stock-deduct-rejection-metrics.md)、[扣减结果计数](stock-deduct-applied.md)、[监控面板](monitoring-dashboard.md)、[库存不足两端对账](rejection-cross-check.md)、[健康检查与探针](health-probes.md)、[网关路由表健康检查](gateway-route-health.md)、[网关服务路由](gateway-routes.md)、[网关下游失败响应](gateway-downstream-failure.md)、[路由级超时](gateway-route-timeout.md)、[路由级连接超时](gateway-connect-timeout.md)、[路由诊断端点](gateway-routes-endpoint.md)、[白名单命中计数](gateway-auth-whitelist-metrics.md)、[消费停摆检测](consumer-lag.md)、[outbox 补偿巡检](outbox-patrol.md)（含单轮耗时与变慢告警，见 [巡检耗时](outbox-patrol-duration.md)；含停摆心跳，见 [巡检心跳](outbox-patrol-heartbeat.md)）、[outbox 表归档](outbox-archive.md)（含按 topic 分档，见 [归档分档](outbox-archive-topic-retention.md)）、[运行时看板](runtime-dashboard.md)（JVM/HTTP/连接池，含 5xx 比例告警；含[归档任务面板](archive-dashboard.md)）、[积分过期任务心跳](point-expiry-heartbeat.md)（轮数/耗时/整轮失败，含停摆与变慢告警，见 [管理端点](point-expiry-admin-endpoint.md)）、[运维演练脚本](operational-drill.md)、[告警与手册的链接](alerting-runbook-link.md)、[发布静默](release-silence.md)、[发布后冒烟](release-smoke.md)、[发布编排](release-orchestration.md)、[冒烟报告](smoke-report.md)（含[冒烟没过写卡在哪](smoke-failure-pinpoint.md)、[报告跟着单子走](ticket-report-copy.md)）、[最近一次发布](release-record.md)、[发布记录历史](release-history.md)（含[按类型与时间窗过滤](release-history-filter.md)、[按镜像过滤](release-history-image-filter.md)）、[发布统计](release-stats.md)（含[同镜像重启计数](release-stats-reboots.md)、[按环境看统计](release-stats-environment.md)）、[发布版本台账](release-version-ledger.md)（含[台账也按环境看](release-versions-environment.md)）、[单条发布记录详情](release-record-detail.md)、[报告原文的地址](release-report-pointer.md)、[报告字段上限](release-report-field-limits.md)、[发布记录的回滚关联](release-record-rollback-link.md)、[回滚单的版本来源](release-rollback-source.md)、[回滚存活统计](release-rollback-age-stats.md)、[快速回滚告警](release-fast-rollback-alert.md)、[回滚到未知版本](release-rollback-unknown-version.md)、[回滚目标核对率](release-rollback-target-check.md)（含[核对率与跨度也按环境看](rollback-targets-environment.md)）、[回滚跨度](release-rollback-span.md)、[回滚跨度告警](release-rollback-wide.md)、[回滚当场报跨度](rollback-span-hint.md)、[跨度进单子](rollback-span-ticket.md)、[版本跨度](release-revision-gap.md)、[中间的发布](release-gap-detail.md)、[退回去的版本](rollback-target-health.md)、[还能再退几个版本](release-version-earlier.md)、[候选版本](rollback-candidates.md)、[处置建议](rollback-advice.md)、[若回滚预演](release-rollback-option.md)（含[若回滚看横跳史](release-rollback-option-history.md)）、[undo 落点](rollback-undo-target.md)、[滚回记录核对](rollback-record-match.md)、[没填目标当场提一句](rollback-unfilled-hint.md)、[漏填还在不在继续](rollback-last-unfilled.md)、[回滚单写核对习惯](rollback-check-habit.md)、[近期表现](release-recent-stats.md)（含[读口按环境筛](release-read-environment.md)）、[回滚单写近期表现](rollback-recent-stats.md)、[以前退回来过](rollback-history-repeat.md)、[近 7 天没发过时写上次](release-recent-gap.md)、[发布后体检](release-fast-rollback-hint.md)、[这版活了多久](release-survival-time.md)、[单子写不进去](release-ticket-write-fallback.md)、[谁发的](release-operator.md)、[记录里带人](release-operator-record.md)、[历史按人筛](release-history-operator-filter.md)、[按人看统计](release-operator-stats.md)（含[按小时看窗口](release-operator-stats-hours.md)）、[发布记录留存](release-retention.md)（含[清理结果带上删掉的那段](release-retention-removed-range.md)、[收尾提一句该清了](release-retention-prompt.md)、[按窗口分档](release-retention-tiers.md)）、[发布指标闭环](release-metrics-consistency.md)、[文档数字对账](doc-numbers-check.md)、[参数收进来就得用](release-param-guard.md)、[值班先看状态](release-status-command.md)、[按镜像查记录要给哪一列建索引](release-image-index.md)、[脚本改了没人跑 ALTER](release-schema-check.md)、[结构体检接到能看见的地方](release-schema-endpoint.md)、[一次看一组服务](release-status-services.md)、[同批版本](release-ticket-batch.md)、[批次落库](release-batch-record.md)、[发布运维链路收口](release-ops-wrapup.md)、[静默去重](silence-idempotent.md)、[并发发布互斥](release-concurrency-guard.md)、[发布版本留痕](release-image-trace.md)、[发布前后版本对比](release-version-diff.md)、[发布单](release-ticket.md)（含[环境写进单子](release-ticket-environment.md)、[触发进单子](release-trigger.md)、[环境与触发落库](release-environment-trigger-store.md)）、[发布单路径进监控](release-ticket-path.md)、[发布回滚超时提醒](release-rollback-overdue.md)、[一键回滚](release-rollback.md)（含[回滚后自查](rollback-post-check.md)）、[回滚也进监控](release-rollback-record.md)、[发布 / 回滚时间线](release-timeline-panel.md)、[告警回执](alert-receipt.md)（含[回执看板](alert-receipt-dashboard.md)、[出站通知](alert-notify-webhook.md)、[恢复通知](alert-notify-resolved.md)、[通知重投](alert-notify-retry.md)（含[死信清理](alert-notify-retry-archive.md)、[重投与死信的告警](alert-notify-alerting.md)、[按严重度过滤出站](alert-notify-severity-filter.md)、[告警事件留存](alert-event-retention.md)））、[服务包里的 JDBC 驱动](service-jdbc-driver-packaging.md)、[管理端点读数](outbox-admin-readings.md)、[下一轮执行时间](outbox-admin-next-run.md)、[跑批前看看机器上还有谁](verify-preflight.md)、[跑挂了摘要会说「像抖动」](verify-flake-triage.md)、[跑得慢也说一句](verify-slow-run.md)（含[台账带上一行里的并发数](verify-duration-concurrency.md)、[跑挂了别再手抄模块名](verify-rerun-failed.md)）、[14 条测试从来不跑](build-reactor-coverage.md)、[有测试的模块必须在默认 reactor](reactor-coverage-guard.md)、[清单声明 9 个镜像，CI 只构建 3 个](image-build-coverage.md)、[清单的端口与服务端口对不上](k8s-port-mapping.md)、[Service 选不到 Pod](k8s-service-wiring.md)、[引用悬空与 Job 的时长上限](k8s-manifest-refs.md)、[上线前会漏换的那几个值](k8s-placeholders.md)、[发布成功了，跑的还是上一版](k8s-image-tags.md)、[停机那 40 秒里到底发生了什么](k8s-shutdown.md)、[liveness 与 readiness 看着对称，语义正好相反](health-groups.md)、[清单里写的那些名字，一半不在清单里](k8s-endpoints.md)、[连不上 TC 不是「事务降级」，是 Pod 起不来](k8s-seata.md)、[同一段 seata 配置，三份文件各写一遍](seata-config.md)、[仓库里躺着 49 个别人的文件，包名还是我们的](vendored-code.md)、[库存桩自己报名字](stub-self-check.md)、[CI 上跑的是 node24，我们的 action 还写着 node20](ci-actions.md)、[alert 读的是 DB_USER，清单给的是 DB_USERNAME](db-account.md)、[文档里指的每个文件都得在](doc-links.md)（含[路径后面跟了个行号](doc-links-line-number.md)）、[设计文档写完了，索引里却没有它](design-index-coverage.md)、[门禁写了 26 个，README 里只讲得清 23 个](gate-docs-coverage.md)、[服务读的变量，清单得真的给](k8s-env-vars.md)、[写出来的门禁，两个入口都得真的调用它](gate-wiring.md)、[容器不以 root 跑，清单里得有人强迫](k8s-security.md)、[根文件系统只读，容器能写到哪儿得逐处指明](k8s-readonly-root.md)、[restricted 档位：让 apiserver 在 apply 时就拦](pod-security-restricted.md)、[70 个指标声明，先前只有 7 个有人看着](metric-declaration-reconciliation.md)、[58 个测试容器，只有一个能认出来是谁起的](testcontainers-own-label.md)）、[容器跑到一半被人删了，测试只会说「连不上库」](testcontainers-killed-midrun.md)、[发布卡住的时候，k8s 还在滚，脚本已经认输了](k8s-rollout-timing.md)）、[库不响应的时候，测试会一直等下去](testcontainers-query-timeout.md)）、[测试里的等待没有上限](test-waits-without-timeout.md)）、[同一个 topic 名，六处各写一遍](kafka-topic-single-source.md)）、[调了 for:，值班手册还停在旧话](alert-for-duration.md)）、[诊断说这是抖动，可失败的是死锁](failure-triage-attribution.md)）。

部署层的探针分组与优雅停机不属于某个服务组件：共享配置在 `athena-common-web` 的 `athena-common.yml`，网关 / Eureka / api-docs / admin / alert 各自维护，清单参数统一在 `deploy/kubernetes/`。

## 执行顺序与叠加关系

同一个接口同时挂幂等和限流时，切面顺序是限流 → 幂等 → 业务（`RateLimitAspect` 为 `HIGHEST_PRECEDENCE + 50`，`IdempotentAspect` 为 `+ 100`）。即先判断「这个租户/接口是不是超配额」，再判断「这次请求是不是重复」。这样超量请求不会白占一次幂等 key，重复请求也不会白扣一个令牌。

两者都在事务切面之外，被拒绝的请求不会先占一个数据库连接。

熔断作用在 Feign 客户端上，和上面两个切面不在一条链路上：它保护的是「本服务调用下游」的那一跳，降级结果最终由业务代码决定怎么处理——order 的做法是把非成功 `Result` 转成 `ApiException` 让本地事务回滚。

## 熔断实现二选一

`athena.circuitbreaker.*` 只允许一个实现生效。同时引入 resilience4j 版和 Sentinel 版时，`CircuitBreakerConflictGuard` 在启动阶段直接失败并提示该删哪个依赖，避免「两个都装、实际只有一个在工作」这种线上难查的状态。

Sentinel 版在 `extensions/` 下，需要 `-Pextensions` 才参与构建，默认不引入。

## 测试覆盖

| 模块 | 用例数 | 覆盖重点 |
| --- | --- | --- |
| idempotent | 23 | 参数去重、令牌一次性、TTL、并发 `SETNX` 唯一性、Redis 故障 fail-closed |
| ratelimit | 20 | 令牌桶补充、维度隔离、429 响应体、fail-open、Lua 并发额度精确 |
| circuitbreaker（resilience4j） | 10 | 默认策略、配置覆盖、冲突守卫、真实 Feign + HTTP 桩触发熔断 |
| circuitbreaker（sentinel） | 10 | 规则注册、`BlockException` 映射、冲突守卫 |
| reliable-message | 79 | 事务内落库、`SKIP LOCKED` 并发抢占、指数退避、死信、消费去重、死信重投与告警指标（含真实 actuator HTTP）、去重表分批归档、`dispatch-enabled=false` 不装投递定时器；补偿巡检 8 例（PENDING/SENDING 超期线、死信滞留时长、只读不动数据、表缺失兜底、无 MeterRegistry 降级、阈值校验）；outbox 表归档 9 例（只删 SENT、分批、指标绑定、表缺失兜底）+ 装配 2 例；管理端点带巡检/归档读数 2 例（含读数缺省为 null）；nextRunAt 2 例（跑过才有值、失败轮也写）；单轮耗时 2 例（真测、失败轮也记）；归档按 topic 分档 3 例（短窗口提前删、长窗口不被默认档误删、预算共享） |
| reliable-message-kafka | 45 | 阻塞等 ack、消息头去重、异常 rethrow、装配顺序（顶掉默认日志投递）、真实 Kafka + MySQL 端到端、消费侧指标三种结果与 NOOP 退化 |
| gateway | 81 | 令牌桶真实 Redis、429 + `Retry-After`、维度选择、fail-open、鉴权路由、路由表静态约束、四条服务路由的路径原样转发；下游不可用 4 例（连接被拒 503、超时 504、业务 5xx 透传、未知路径 404）；路由级超时 4 例；路由诊断端点 14 例（超时来源三分支、实例数降级、默认不暴露）；白名单命中 6 例（标签是配置项、预检不计数、默认名单不许有业务前缀） |
| order-service | 34 | 下单链路：正常落库、扣减用订单主键做幂等键（含桩上真实 POST body 断言）、主键未回填时拒扣、降级 503、事务回滚、熔断打开后不再打下游；下单后 outbox 投递到真实 Kafka；入口幂等 6 例（首单回填、同号重放、并发同号只一单、库存失败不烧号、参数矩阵 400、老 GET 405）；幂等表归档 12 例（窗口边界、未回填行不删、分批、指标、失败兜底、配置校验、部署开关）；拒绝原因 7 例（四个参数分支、库存不足与下游不可用分开、重放不算拒绝、409 撞号） |
| stock-service | 78 | 扣减成功与扣光、库存不足 409 一行不改、商品不存在 404、参数矩阵 400、并发两笔各扣 6 只成一笔、数据库 CHECK 拒绝负数、HTTP 状态码、同号重发只扣一次、并发同号只成一笔、409 不烧幂等号（补货后可重试）、`deductNo` 校验、老 GET 路径返回 405 且库存不动、归档只删窗口外且分批生效、表不存在不打死任务、归档参数校验、删除行数与行数指标、清单里归档开关必须打开、归档管理端点 4 例（快照、触发、并发跳过、表缺失不抛）；拒绝原因 10 例（六个 reason 各自归属、幂等命中与成功不计数、真实容器里计数能加上）；扣减结果 2 例（true/false 分离、未记过无 series） |
| alert-service | 5 | 消费侧模板：坏消息必须抛出、真实 Kafka + MySQL 只处理一次、重复消息被去重表挡下、只消费不发时不起投递定时器 |
| point-service | 116 | 积分规则取整、事件解析、幂等入账、去重键归档后重放仍不重复加分、新用户自动建账户、流水查询排序/limit/400、批次建批与 ttl、先到期先扣与跨批扣减、扣减失败批次回滚、过期任务幂等/余额不足回滚/批次大小截断、过期满轮心跳与整轮失败计数（含无 MeterRegistry 降级）、过期任务管理端点四例（快照、触发、并发跳过、失败不抛）、对账三类结果与指标（含余额对批次）、调账两种模式（补偿不改变差额 / 修复清零并补齐批次）、调账并发同号只生效一次、调账接口 400/409/404、调账记录键集翻页不重不漏、扣减不超额与同号幂等、批次查询默认只看可用批次与过期标记、部署清单里后台开关必须打开、回填 SQL 只补无批次账户且可重跑 |

集成测试统一用 Testcontainers（`mysql:8.4`、`redis:7.4-alpine`、`apache/kafka:3.9.1`）或 JDK `HttpServer` 桩，跑真实 HTTP；断言的是中间件/下游的真实状态，不用 mock 顶替。详细范式见仓库根目录 `TESTING.md`。

## 建表脚本

`docs/sql/reliable-message.sql`（outbox + 消费去重表）、`docs/sql/user.sql`、`docs/sql/order.sql`、`docs/sql/point.sql`（积分账户 + 流水 + 调账审计 + 批次）。服务不自动建表，测试与部署都复用这些脚本，避免 DDL 两份漂移。

去重表带 `idx_consumed_at` 索引（归档按时间分批删时要它）。**存量环境不会自动加索引**，需要手工执行一次：

```sql
ALTER TABLE athena_consumed_message ADD INDEX idx_consumed_at (consumed_at);
```

归档默认关闭，打开方式是 `athena.reliable-message.archive.enabled=true`（`retention` 默认 7 天）；打开后窗口外的去重键会被删除，等于这些消息再出现时按新消息处理。

## 还没做的

- 消费去重表归档已实现（`archive.enabled`，默认关闭），但只做删除、不做归档到历史表；保留窗口需要按各业务「重复入账」的容忍度单独调。
- 消费侧已接 `alert-service`（落库 + [webhook 出站](alert-notify-webhook.md)）与 `point-service`（积分入账）；邮件 / 短信渠道仍未做，`placePoint` 演示路径仍走同步 Feign；积分已支持批次与过期，冻结未做。
- 积分对账只报告不修复（无审计、无法判断该信谁）；人工调账（`point-adjust.md`）已实现：COMPENSATE 业务补偿、REPAIR 以流水为准修余额；仍不做审批流与「以余额为准补流水」。
- RocketMQ / RabbitMQ 的桥接实现：目前只有 Kafka 版本，其余按需再补。
- 网关健康检查与 k8s 探针接线：`/actuator/health` 已可用，`deploy/kubernetes/` 已接 liveness / readiness 分组探针。注意**聚合端点不能当探针**——它含 `discoveryComposite`，没有注册中心时必然是 DOWN（见 [流水线为什么一直红](ci-timezone-red.md)）。
- seata 的配置已收成一份事实（`application.yml` 说清开关/分组/`file` 注册，`application-k8s.yml` 只覆盖地址），但**分布式事务默认关着**：清单不含 seata-server，本机也没有，要开得自己起一个 TC（见 [同一段 seata 配置，三份文件各写一遍](seata-config.md)）。
- `examples/redisson/` 那 49 个「Redisson 用法参考」已删除：它们是官方示例的拷贝（版权头还是 Nikita Koksharov）、包名被改成本项目前缀、没有 pom、从来没编译过（单独编 44 条错），见 [仓库里躺着 49 个别人的文件，包名还是我们的](vendored-code.md)。

- 设计文档的「验证计划」是写代码之前的打算，落地时类名拆开、并进相邻的类，那一段不会有人回头改：648 处引用里 9 个名字在仓库里根本不存在，照着 `-Dtest=` 跑只会拿到 `No tests were executed`，见 [文档里点名的测试类，仓库里没有](doc-test-class-names.md)。

- 基线句里那 17 个模块的用例数是上一轮构建的读数，每加一条用例就得手工改一项再改总数，改漏没人喊：现在从 `target/surefire-reports` 里数出来对账，报告不全就跳过，见 [1002 条这个数是数出来的，不是记下来的](test-case-counts.md)。

- 手册里「第一眼看」那句 `curl 127.0.0.1:8020/order/reconciler` 的端口是编的：order-service 听在 8011，全仓库只有这三行有 8020。`[runbook]` 管端点、`[k8s-ports]` 管清单，手册里的「IP:端口」两边都不属于，见 [手册让你敲的那个端口，服务没在听](runbook-addresses.md)。

- 告警规则、看板、Alertmanager 的 `group_by` 与 `inhibit_rules` 四处都按 `application` 分组，可代码里一次都没注册过这个 label：不报错，只是不按它分组、抑制从「同一服务」扩成「全机器」，见 [告警按 application 分组，可没有一条指标带它](alert-label-sources.md)。

- `prometheus.yml` 写着 `rule_files: rules/*.yml`，compose 却只挂了 `prometheus.yml` 这一个文件：容器里没有 `rules` 目录，glob 一个都没匹配到，Prometheus 不报错也不告警，45 条告警一条都没生效，见 [规则文件都在，可 Prometheus 一条都没加载](prometheus-rules-mount.md)。

- 用哪个 Java 记在三处（`pom.xml` 的 `<java.version>`、CI 的 `setup-java`、`Dockerfile` 的运行镜像），只有「运行时镜像比编译基线低」会在构建全绿之后让容器崩在第一行，见 [三处写着用哪个 Java，只有一处会让容器起不来](java-baseline.md)。

- 监控栈镜像 tag 在 compose 之外又被抄了五处（`verify.sh` 的 amtool、`drill.sh`、`TESTING.md`、设计文档），升级 compose 之后 `amtool check-config` 校验的是旧版本行为，假红假绿都不报错；顺带发现规则语法在 CI 上一直是跳过的，见 [升级 compose 里的镜像版本，校验还在用旧的](monitoring-image-pins.md)。

- 一个服务的名字写在四处（`spring.application.name`、`application` 指标标签、`prometheus.yml` 的 `job_name`、规则与用例里的字面值），改一处另外三处都不报错；用例里还写着真机不会出现的全名，见 [一个服务有四个名字，改一处另外三处不报错](service-name-chain.md)。

- 监控栈三个容器互相调靠 compose 服务名 + 容器内端口，而「容器内端口」写在三处（镜像默认、`--web.listen-address`、`ports` 右侧），`prometheus.yml` 的 `alertmanager:9093` 与 Grafana 数据源各写一遍；端口改了告警全发不出去，而 `/api/v1/alertmanagers` 里照样显示 active，见 [告警发不出去，界面上看不出来](monitoring-wiring.md)。

- promtool 用例的 `eval_time` 与规则的 `for:` 是同一份「等多久才 firing」写两个文件，落在 `for` 之前的空断言恒真、「不许报」其实什么都没验（本仓 `stock-reconcile-failed` 就这么写了很久，同一份数据 36 分钟时确实 firing），空断言挂错 `alertname` 时 promtool 照样绿，见 [这条断言永远为真](rule-test-times.md)。

- 值班手册第 8/9 节写的告警节奏（分组 `alertname + application`、critical 10s 后发每小时重提、warning 30s 后发每 4 小时重提、静默默认 30 分钟最长 4 小时）是 `alertmanager.yml` 与 `silence.sh` 的人话版；把 `repeat_interval` 从 4h 拉到 12h 而不改手册，值班会按错的节奏推断「还会不会再提」，见 [手册写 4 小时，配置是 12 小时](alert-routing-constants.md)。

- `deploy/kubernetes/45-point-backfill.yaml` 的 ConfigMap 里那段 `INSERT INTO point_lot(…)` 与 `docs/sql/point.sql` 的建表是同一份表结构，中间没有任何检查：给 `point_lot` 加一个 `NOT NULL` 列，回填就在集群里炸（实测 `Field 'lot_no' doesn't have a default value`），而 `[k8s]` 只做 dry-run、CI 全绿，见 [回填 SQL 只在集群里跑一次](backfill-sql-columns.md)。

- `alertmanager.yml` 的 `inhibit_rules` 用 `severity=~"warning|critical"` 当 target，注释说「就别再报同一服务的单条下游失败」，实际把全部 45 条告警一起兜住：服务 5xx 时对账、过期、发布告警一条都不发，而 `amtool check-config` 只检查 matcher 能不能编译，见 [抑制规则兜多大](inhibit-scope.md)。

- `docs/runbook.md` 里每个「第一眼看」的端点与方法，与代码里的映射是同一份事实的两处表述：路径写错 `404`、方法写错 `405`、端口写错也 `404`，而 `[runbook]` 只判了端口与 actuator 端点存在性，见 [手册里的端点，代码里还有没有](runbook-endpoints.md)。

- 文档里 `scripts/` 下脚本后面跟的参数是「命令」，脚本 `case` 里的分支是「它认什么」：`release.sh` 的 `--selfcheck` 少一个连字符就落进 `die_usage`，一个自检剧本都不跑而只打印「未知参数」，见 [文档里教人敲的参数，脚本还认不认](script-flag-drift.md)。

- 管理端点要三处同时成立才算「能敲」：代码里有 `@Endpoint(id = ...)`、配置的 `exposure.include` 放行了它、手册没漏写前提。仓库默认只放行 `health,info,metrics,prometheus`，手册第 6 节教的八个端点全部 `404`，而 `404` 与「端点不存在」长得一样，见 [管理端点：装了、放行了、手册也没骗人](actuator-exposure.md)。

- 代码里的表名（字符串字面、mapper XML、`@TableName` 注解）与 `docs/sql/` 里建的表是同一份事实的两处表述：表名写错的服务照样启动，第一次真的查到它才 `Table doesn't exist`，而归档、定时任务这类路径可能几天都不被调用。`athena-component-mybatis-plus` 里就躺着一套 demo，7 条语句全指向 `user` 这张从不存在的表，见 [代码里写死的表名，建表脚本里有没有](sql-table-names.md)。

- 演练段名九个在 `drill.sh` 里抄三遍（用法注释、默认全跑数组、`case` 分发），文档里还有第四处；默认数组漏段时 `./scripts/drill.sh` 少跑一段而退出码仍是 0，这是「越错越安静」的那种。改成单一名单 + 机械映射分发，门禁只守文档那份消不掉的重复，见 [演练段名：四处抄同一份名单](drill-segments.md)。

- 三个结构体检组件（`StockSchemaCheck` / `ReleaseSchemaCheck` / `OrderKindAudit`）期望的 8 条约束与索引都写进了基线建表脚本，而 `docs/sql/upgrade/` 只有一份脚本覆盖其中 3 条——剩下 5 条老库没有任何可执行路径，只能抄启动日志，抄错列顺序还会得到一条半残索引。补齐幂等升级脚本并用门禁守两个方向，见 [代码期望的 schema：老库没有可执行的升级路径](upgrade-scripts.md)。

- `scripts/release.sh` 的 `--application` / `--services` / `--batch` 收服务名，但仓库里没有这份名单：拼错一个字母不报错，一路建静默、写单子、上报一条不属于任何服务的 `smoke_ok`；Deployment 名还靠后缀现推，对 `eureka-server` / `admin-server` 是错的。收成一张表 + 认不出就退出 2，见 [release.sh 认的服务名：一张没人守的名单](release-service-names.md)。

- 静默按 `application` 精确匹配，而 `silence.sh` 不认识这些名字：名字拼错时 Alertmanager 照样收下 matcher，`start` 打印「静默已生效」退出 0，却一条告警都压不住。名单搬出脚本成 `scripts/service-names.txt`，`release.sh` 与 `silence.sh` 都读它、三个入口都在发请求前认名字，见 [静默按 application 匹配，而静默脚本不认识这些名字](silence-service-names.md)。

容器自己也得报得出来：`drill.sh` 的三个容器与 CI 的 `gateway-ci` 从来没打过本仓 label——Java 侧 Testcontainers 都打了，shell 侧漏了，于是「按 label 清理」这个更安全的口径对它们不适用，只能靠名字前缀认，还要人记得上一轮起过什么名字，见 [容器属于谁：起的时候没打 label，清的时候只认 label](container-own-label.md)。

告警里的手册链接是一枚完整 URL，仓库、分支、锚点三件事只在仓库外面成立：62 处 `blob/2025.1.x/` 与 README badge 一起改成分支名后，promtool 十个用例文件全 SUCCESS、七个监控门禁全 OK，而值班点开告警正文里的链接是 404——换开发分支时 CI 也不在新分支上跑，见 [告警里的手册链接：分支名写在 62 个 URL 里，仓库里没有一处权威](runbook-link-branch.md)。


控制台的日志策略一半在 yml、一半在自带的 XML 里：两个服务各带一份 skywalking 示例 `logback.xml`，它 include 了 Boot 的 `base.xml`（那份自带 `CONSOLE`+`FILE` 的 `<root>`）后又声明自己的 `<root>`，logback 多次出现的 `<root>` 是追加——实测同一条 info 在 root 上挂出 4 个 appender、stdout 写两遍，见 [控制台每行日志写两遍：两个服务自带一份 skywalking 示例 logback.xml](logback-double-console.md)。
yml 里的自定义配置键与代码里读它的地方是同一份事实写两遍：`@ConfigurationProperties` 默认 `ignoreUnknownFields=true`，键名敲错、字段改名后绑定器直接跳过、字段留着默认值，启动日志一个字都没有（实测把 `batch-size` 写成 `batchsizee`、值 999 → 字段仍是 200），见 [配置键写错一个字母，什么都不报](config-key-read-points.md)。
网关路由的 `Path=/user/**` 与下游控制器的 `@RequestMapping("/user")` 是同一份事实写两遍：网关不剥前缀、路径原样转给下游，对不上就是 404，而两边各自的测试都是绿的（网关测试的下游是桩服务，不校验路径），见 [网关把 `/user/login` 原样转给下游，下游只映射 `/login`](gateway-route-prefix.md)。
