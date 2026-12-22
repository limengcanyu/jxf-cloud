# 幂等键冲突明细：把「钥匙被复用」从一行日志变成可查的证据

> 状态：设计（未开发）。业务侧第六件，`athena-point-service`。
> 前五件把「同一把钥匙换了参数」都挡住了，这一件解决**挡住之后没人知道**的问题。

## 1. 问题

五处改造之后，键复用一律有响应（409 或 `reused` 指标），但排查时只有两样东西：

| 现在有的 | 能回答什么 | 缺什么 |
| --- | --- | --- |
| `athena.point.deduct/adjust/credit{result=reused}` | 「最近有过几次」 | 哪把钥匙、两边差在哪个字段 |
| 一行 `WARN` 日志 | 当时那一笔的两边值 | 重启/日志滚动/磁盘满之后就没有了；跨天追溯要靠翻日志平台 |
| 409 响应体 | 调用方当场看到 | 调用方不记，服务端也没留 |

于是「上周有个 `deductNo` 一直被换着账户重试」这种问题，只能靠人回忆日志时间点去搜。
指标是计数器（进程重启归零、且无明细），日志是流（不保证留存），两者都不适合当证据。

这一件补一张明细表 + 一个只读查询口：**谁在什么时候，拿哪把钥匙，想记哪一笔，库里那笔是什么样。**

## 2. 口径

- 只在「撞键且参数不一致」时写一行；同参重放（`duplicate`）**不写**——那是正常重试，写进去只会把表灌满。
- 三个入口各写 `kind`：`DEDUCT`（`deductNo`）、`ADJUST`（`adjustNo`）、`CREDIT`（`messageId`）。
- `expected_*` 是**库里那一笔**（先入账的），`actual_*` 是**这次请求**（被拒的）。方向固定，不做「谁先谁后」的推断。
- 不存 `orderId`、不存 `reason`：前者是来源标注，后者是自由文本，都不参与身份判断，存了也只增加噪声。

## 3. 表结构

```sql
CREATE TABLE IF NOT EXISTS point_idempotency_conflict
(
    id             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    kind           VARCHAR(16)  NOT NULL COMMENT 'DEDUCT/ADJUST/CREDIT',
    biz_key        VARCHAR(128) NOT NULL COMMENT '被复用的幂等键',
    expected_code  VARCHAR(64)  NOT NULL COMMENT '库里那一笔的账户',
    expected_count INT          NOT NULL COMMENT '库里那一笔的数量',
    actual_code    VARCHAR(64)  NOT NULL COMMENT '本次请求的账户',
    actual_count   INT          NOT NULL COMMENT '本次请求的数量',
    created_at     DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    KEY idx_kind_created (kind, created_at),
    KEY idx_biz_key (biz_key)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='幂等键冲突明细：同一把钥匙被用来记另一笔账';
```

`biz_key` 给 128：`message_id` 本来就是 128（`point_flow` 同宽），另外两种是 64，取宽的。
索引两个：按类型看最近（运维最常用），按钥匙查历史（「这把钥匙到底被撞过几次」）。

## 4. 写入必须在新事务里

三个入口的事务语义不一样，但有个共同点：**冲突明细必须在 409 回滚之后仍然存在**。

| 入口 | 事务形态 | 直接写在原地会怎样 |
| --- | --- | --- |
| 积分扣减 | `TransactionTemplate.execute` 包住写入 | 409 抛出 → 模板回滚 → 明细一起没了 |
| 积分调账 | 方法级 `@Transactional` | 同上 |
| 积分入账 | 消费者方法级 `@Transactional`，撞键后返回 `false` 正常提交 | 恰好能留下，但不能依赖这种巧合 |

所以明细走独立的 `PointIdempotencyConflictRecorder`，方法上 `@Transactional(propagation = REQUIRES_NEW)`：
挂起外层事务、用新连接提交，外层随后回滚与它无关。

**写失败不能影响主流程**：调用方 `try/catch` 住（catch `Exception` → `WARN` 带原始 key）。
明细是旁路证据，不能因为这张表满了/锁住了就把一个本该 409 的请求变成 500，更不能让消费者卡住。

## 5. 读口

```
GET /point/idempotency-conflict?kind=&limit=20&beforeId=
```

- `kind` 可选，取 `DEDUCT`/`ADJUST`/`CREDIT`，其它值 400（闭集，不做模糊匹配）；
- `limit` 1~100，默认 20；`beforeId` 键集游标（`id < beforeId`），与调账查询同一套写法；
- 返回 `{conflicts:[{id, kind, bizKey, expectedCode, expectedCount, actualCode, actualCount, createdAt}], hasMore}`，
  倒序（新的在前），多查一条判 `hasMore`；
- 只读、无开关：与 `GET /point/flow` 同级，不加 `enabled`。
  写入口（扣减/调账）本来就默认不装配，明细表在有写入口时才有内容。

## 6. 失败隔离与指标

- 指标口径不变：仍然是 `athena.point.deduct/adjust/credit{result=reused}`，明细表不新增指标；
- 明细写失败的日志固定以「冲突明细未写入」开头，便于 grep；日志里带原始 key 与两边值，
  这样即使表写失败，信息也没丢；
- 同一次冲突被重复请求（调用方死循环重试），表里会有多行——这是对的，它反映的是「撞了几次」。

## 7. 不做

- 不做聚合计数端点：按 `kind` 数条数是 Prometheus 的活，表只提供明细；
- 不加告警规则：与调账、入账两件同一口径，面板常驻易疲劳，靠日志与查询口按需看；
- ~~不做归档任务~~ → 已另起一件落地（[冲突明细的归档](point-conflict-archive.md)）：保留窗口 90 天、分批删、`athena.point.conflict.archive{result=deleted|failed}` 与 `rows`/`duration`；归档默认关闭，且只删窗口外的行——幂等不靠这张表，删不会让去重失效；
- 不做「从明细表反推并修正账」：修正账仍走 `REPAIR` 调账，明细只作线索；
- 不把这张表当幂等键用：唯一键还是原来的 `uk_deduct_no` / `uk_adjust_no` / `uk_message_id`。

## 8. 验证计划

1. **明细写入**（`PointIdempotencyConflictTest`，真实 MySQL）：
   - 扣减换账户 409 后表里有一行，`kind=DEDUCT`、`expected/actual` 方向正确；
   - 调账换金额 409 后有一行，`kind=ADJUST`；
   - 入账换金额 `reused` 后有一行，`kind=CREDIT`；
   - 同参重放（`duplicate`）**不写**；
   - 同一个键连续撞两次 → 表里两行（说明记录的是次数，不是去重）。
2. **查询口**（`PointIdempotencyConflictQueryTest`，真实 MySQL + 真实 Tomcat）：
   倒序、`kind` 过滤、`limit=2` 时 `hasMore=true` 且游标翻页不重不漏、`kind` 非法 400、`limit` 越界 400。
3. **变异**：① 把 `REQUIRES_NEW` 去掉 → 扣减/调账那两条红（409 回滚后查不到明细）；
   ② `expected`/`actual` 写反 → 明细断言红。

## 9. 已开发并测过（2026-12-22）

- `docs/sql/point.sql`：新增 `point_idempotency_conflict`（kind / biz_key / expected_* / actual_* / created_at），
  两个索引 `idx_kind_created`、`idx_biz_key`。
- 新增 `PointIdempotencyConflictRepository`（insert + 键集分页查询）、`PointIdempotencyConflictRecorder`
  （`TransactionTemplate` + `PROPAGATION_REQUIRES_NEW`，写失败只 `WARN`）、`PointIdempotencyConflictService`
  （kind 闭集、limit 1~100、beforeId 正整数）、`PointIdempotencyConflictController`
  （`GET /point/idempotency-conflict`，只读无开关）。
- 三个入口挂上：`PointDeductService`（`DEDUCT`）、`PointAdjustService`（`ADJUST`）、
  `PointServiceImpl.creditOnce`（`CREDIT`）；`PointDeductService` / `PointAdjustService` 构造器多一个 recorder 参数。
- 测试：`PointIdempotencyConflictTest`（4 条，扣减/调账 409 后明细仍在、同参重放不写、同键撞两次记两行）、
  `PointIdempotencyConflictQueryTest`（6 条，倒序、kind 过滤、翻页、参数校验、空表）、
  `PointAdjustHttpTest` 加 1 条（409 后能从接口查到明细）、`PointCreditConsumerIntegrationTest` 加断言。
  模块全量 **125 → 136** 全绿。
- 变异两条各自被抓：传播行为改回 `REQUIRED` → 扣减/调账两条红；`expected`/`actual` 写反 → 明细断言红。
- 踩坑：同一 fork 里连跑 `PointAdjustHttpTest` + `PointCreditConsumerIntegrationTest`（各起 MySQL/Tomcat/Kafka）
  会出现 `Failed to obtain JDBC Connection`，单跑与模块全量都正常——属于容器资源争抢，不是代码问题。
