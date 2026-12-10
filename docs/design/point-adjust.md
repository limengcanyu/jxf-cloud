# 人工调账与审计（point-service）

## 1. 目标与边界

对账（[point-reconcile.md](point-reconcile.md)）只能告诉你「哪个账户的余额和流水合计对不上」，对不上之后怎么办没有下文：现在的答案是「DBA 上生产库手改 `point_tbl`」。这条路的问题不是危险，而是**改完更乱**：

- 手改余额不写流水，改完对账继续报同一笔，告警永远不恢复，最后所有人都学会忽略它；
- 没有操作人、没有原因、没有改前改后值，事后无法回答「这笔钱谁动的」；
- 没有幂等，运维脚本重跑一次就多扣一次。

这一件补一个受控的写入口：**调账必须同时留下一条审计记录和一条流水**，让余额与流水重新自洽，对账自然恢复。

边界：

- 只做**单账户、单次、立即生效**的调整。不做审批流、不做批量导入、不做定时调账——这三样都需要工作流引擎和审批人体系，不是积分服务该承担的东西。
- 不做「按流水重算」的自动修复，理由见对账文档第 2 节；调账是人对差异的判断结果，必须带 `reason`。

## 2. 接口

```
POST /point/adjust
```

请求体（`PointAdjustRequest`）：

| 字段 | 类型 | 必填 | 约束 | 说明 |
| --- | --- | --- | --- | --- |
| `adjustNo` | String | 是 | 1~64，全局唯一 | 幂等键，由调用方生成（单据号 / UUID） |
| `pointCode` | String | 是 | 1~64 | 积分账户 |
| `count` | int | 是 | 非 0，绝对值 ≤ 1000000 | 正数加、负数减 |
| `reason` | String | 是 | 1~200 | 调账原因，必须写清是哪笔差异 |
| `operator` | String | 是 | 1~64 | 操作人（工号 / 邮箱） |

响应 `data` 为 `PointAdjustResult`：`adjustNo`、`pointCode`、`count`、`balanceBefore`、`balanceAfter`、`applied`。

语义约定：

- **重复 `adjustNo` 返回 200 + 首次的结果，`applied=false`**。不用 409。调用方超时重试时最需要的是「到底成没成、现在余额多少」，扔一个冲突错误等于让调用方自己去查。
- 余额不足（扣完为负）返回 409，`Result` 错误体，与其他接口一致。
- 参数问题返回 400，校验在 service 层，不起 web 容器也能测。

接口由 `athena.point.adjust.enabled` 控制，**默认关闭**：控制器整个类不装配，路径直接 404。高危写接口「默认不存在」比「存在但靠 if 挡着」更难被误开。

## 3. 表结构

```sql
CREATE TABLE IF NOT EXISTS point_adjust
(
    id             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    adjust_no      VARCHAR(64)  NOT NULL COMMENT '调用方幂等键',
    point_code     VARCHAR(64)  NOT NULL,
    count          INT          NOT NULL COMMENT '变动值，正加负减',
    balance_before INT          NOT NULL,
    balance_after  INT          NOT NULL,
    reason         VARCHAR(200) NOT NULL,
    operator       VARCHAR(64)  NOT NULL,
    created_at     DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_adjust_no (adjust_no),
    KEY idx_point_code_created (point_code, created_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='积分人工调账审计';
```

同时改 `point_flow`：`count` 的注释从「本次入账积分，正数」改为「本次变动积分，入账为正、人工扣减为负」。字段类型 `INT` 本来就允许负数，改的只是语义——之前没人写负值，现在有了。

流水这条记录的必要性：**调账不写流水，对账就永远不恢复**。`message_id` 取 `point-adjust:<adjustNo>`，与订单入账共用 `uk_message_id`，等于给调账又加了一层唯一约束。

## 4. 一次调账的写入顺序

在一个本地事务里，按「锁账户 → 改余额 → 写审计 → 写流水」：

1. 先查 `point_adjust WHERE adjust_no = ?`。命中说明是重试，直接返回既有结果（快路径，覆盖绝大多数重复请求）。
2. `SELECT count FROM point_tbl WHERE point_code = ? FOR UPDATE` 锁住账户行，得到 `balanceBefore`。
   - 行不存在且 `count < 0`：余额不足，409。
   - 行不存在且 `count > 0`：允许，后续 upsert 建账户。
3. `after = before + count`，`after < 0` 直接 409 回滚。
4. `UPDATE point_tbl SET count = ? WHERE point_code = ?`。持有行锁，写绝对值是安全的；不用 `count = count + ?` 是因为要同时拿到改前改后。
5. `INSERT point_adjust`（含 before/after）。撞 `uk_adjust_no` 说明有并发同号请求，事务回滚——**余额也不会变**，这是同事务的意义。
6. `INSERT point_flow(message_id = 'point-adjust:' + adjustNo, count = delta, order_id = NULL)`。

第 5 步撞键的处理需要说清：`@Transactional` 方法内 catch 再查库是不可靠的（事务已被标记 rollback-only）。所以 `PointAdjustService` 不靠自调用代理，而是注入 `TransactionTemplate` 在方法内显式开事务，外层 catch `DuplicateKeyException` 后重新按 `adjustNo` 查一次审计表，返回 `applied=false`。并发窗口里第二个请求看到的必然是已提交的那条记录。

锁粒度：`FOR UPDATE` 只锁单行，调账是人工低频操作（一天几十次量级），悲观锁比乐观重试更省事，也不会和 `creditOnce` 的 upsert 冲突——后者是 `ON DUPLICATE KEY UPDATE`，同样要行锁，天然互斥。

## 5. 与对账的闭环

调账成功后：

- `point_tbl.count` 变了 `delta`，`point_flow` 也多了一条 `delta`，两边同时动，`balance = SUM(flow.count)` 恒成立；
- 下一轮对账该账户不再出现在不一致列表里，`athena.point.reconcile.last.mismatch` 回落——这是「告警恢复」的唯一正确方式；
- 差异原因由 `point_adjust.reason` 留档，事后能把「对账报了什么」和「人怎么处理的」对起来。

这也是为什么不提供「手工 SQL 修复」：绕过接口改库，等于绕过了流水和审计，对账会一直响。

## 6. 指标

`athena.point.adjust`（Counter），标签 `result`：

- `applied` —— 真正改了余额；
- `duplicate` —— 幂等命中，未改动；
- `rejected` —— 余额不足或参数非法。

不新增告警规则：调账是人工操作，次数本身不说明问题。真要看异常，`applied` 突增配合 `operator` 维度更适合在日志里查；将来接审计平台再谈。

## 7. 安全

服务内目前没有接口级鉴权（整个 point-service 都在内网），网关是自动路由 + 白名单模式。因此：

- 调账接口**默认不装配**，生产只在需要时打开；
- 打开后必须确保网关不对公网暴露该路径，或者由管理后台带身份调用；
- `operator` 由调用方传入，服务不校验真实性——这一层责任在调用方，等接统一鉴权后再从令牌里取。

## 8. 测试与验收

| 测试类 | 覆盖点 |
| --- | --- |
| `PointAdjustServiceTest`（真实 MySQL） | 加分、扣分、余额不足 409、同号重试返回首次结果且余额只变一次、两线程并发同号只生效一次、参数校验 400、调账后对账为 0 |
| `PointAdjustHttpTest`（真实 Tomcat） | 开关打开时 200 且响应体是 `Result`；开关关闭时 404 |

验收标准：

1. 每次成功调账都同时产生 `point_adjust` 与 `point_flow` 各一行，且 `balance_after` 与 `point_tbl` 一致。
2. 同一 `adjustNo` 调两次，余额只变一次，第二次 `applied=false` 且返回的 `balanceAfter` 与第一次相同。
3. 调账修好差异后，`PointReconciler.reconcileOnce()` 对该账户返回不一致 0 条。
4. 全量 `mvn -B -Pexamples,extensions clean install` 通过。

## 9. 不做的事

- 审批流、双人复核：需要工作流与审批人体系，现阶段人为控制靠 `operator` + 审计表。
- 批量调账 / Excel 导入：一次一条，批量请调用方循环并自带幂等键。
- 调账撤销接口：撤销就是一笔反向调账，用新 `adjustNo` 走同一接口，不引入「作废」状态。
- 冻结 / 有效期 / 扣减规则：属于积分域的业务模型，另起一件。
