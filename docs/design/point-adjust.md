# 人工调账与审计（point-service）

## 1. 目标与边界

对账（[point-reconcile.md](point-reconcile.md)）只能告诉你「哪个账户的余额和流水合计对不上」，对不上之后怎么办没有下文：现在的答案是「DBA 上生产库手改 `point_tbl`」。这条路的问题不是危险，而是**改完更乱**：

- 手改余额不写流水，改完对账继续报同一笔，告警永远不恢复，最后所有人都学会忽略它；
- 没有操作人、没有原因、没有改前改后值，事后无法回答「这笔钱谁动的」；
- 没有幂等，运维脚本重跑一次就多扣一次。

这一件补一个受控的写入口：任何余额变动都必须留下一条审计记录，且必须让对账能收敛。

边界：

- 只做**单账户、单次、立即生效**的调整。不做审批流、不做批量导入、不做定时调账——这三样都需要工作流引擎和审批人体系，不是积分服务该承担的东西。
- 不做「按流水自动重算」的无人值守修复，理由见对账文档第 2 节；修复必须由人发起并带 `reason`。

## 2. 两种模式，不能合并

这是本设计最关键的一点：**「业务补偿」和「修账」是两个动作，用同一个接口语义会互相抵消**。

设某账户余额 `B`、流水合计 `F`，差额 `D = B - F`。

- 一笔同时改余额和流水的调账 `delta`：变成 `B+delta` 与 `F+delta`，`D` 完全不变。余额和流水对不上时，这种调账**永远修不好账**，只是把两条错的数据一起挪了一段。
- 要清零 `D`，必须只动一边。

所以接口带 `mode`：

| mode | 语义 | 动谁 | 对 `D` 的影响 | 适用场景 |
| --- | --- | --- | --- | --- |
| `COMPENSATE`（默认） | 业务补偿：补发 / 扣回积分 | 余额 + 流水，同一个 delta | **不变** | 账本来是平的，业务上要给用户加减分 |
| `REPAIR` | 对账修复：以流水为准重算余额 | 只改余额（`count = F`），不写流水 | 清零 | 对账报了不一致，人确认流水是对的 |

`REPAIR` 以流水为准而不是以余额为准，理由：`point_flow` 是不可变明细、有唯一键保护，`point_tbl.count` 是聚合值、可被手改。聚合错、明细对的概率远高于反过来。账户行整个不存在（孤儿流水）时，`REPAIR` 直接按 `F` 建行，一并修掉。

## 3. 接口

```
POST /point/adjust
```

请求体（`PointAdjustRequest`）：

| 字段 | 类型 | 必填 | 约束 | 说明 |
| --- | --- | --- | --- | --- |
| `adjustNo` | String | 是 | 1~64，全局唯一 | 幂等键，由调用方生成（单据号 / UUID） |
| `pointCode` | String | 是 | 1~64 | 积分账户 |
| `count` | int | COMPENSATE 必填 | 非 0，绝对值 ≤ 1000000 | 正数加、负数减；REPAIR 模式必须为空或 0 |
| `mode` | String | 否 | `COMPENSATE` / `REPAIR` | 缺省 `COMPENSATE` |
| `reason` | String | 是 | 1~200 | 调账原因，必须写清是哪笔差异 |
| `operator` | String | 是 | 1~64 | 操作人（工号 / 邮箱） |

响应 `data` 为 `PointAdjustResult`：`adjustNo`、`pointCode`、`count`、`balanceBefore`、`balanceAfter`、`applied`。其中 `count` 是**实际生效差额**（`balanceAfter - balanceBefore`），REPAIR 模式下由流水重算得出。

语义约定：

- **重复 `adjustNo` 返回 200 + 首次结果，`applied=false`**。不用 409：调用方超时重试时最需要知道的是「到底成没成、现在余额多少」。
- **同一个 `adjustNo` 换了账户、模式或金额返回 409**（「同一个 adjustNo 之前调的是另一笔（账户、模式或金额不同），请换一个 adjustNo」）。身份是 `pointCode` + `mode` +（仅 `COMPENSATE` 时）`count`：`count` 在 `REPAIR` 下是算出来的差额，不是申请值，所以那一档不比。库里 `mode` 为 `NULL` 的老行只比账户——那时的 `count` 语义不可考，宁可放过一次也不误伤合法重试。
- **REPAIR 时账已平**：返回 200 + `applied=false`、`count=0`，不写审计。重跑安全，也不会用无意义的零变动记录污染审计表。
- 余额不足（扣成负数）返回 409；参数问题返回 400。错误体都是 `Result`。

接口由 `athena.point.adjust.enabled` 控制，**默认关闭**：控制器整个类不装配，路径直接 404。高危写接口「默认不存在」比「存在但靠 if 挡着」更难被误开。

## 4. 表结构

```sql
CREATE TABLE IF NOT EXISTS point_adjust
(
    id             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    adjust_no      VARCHAR(64)  NOT NULL COMMENT '调用方幂等键',
    point_code     VARCHAR(64)  NOT NULL,
    count          INT          NOT NULL COMMENT '实际生效差额，正加负减；COMPENSATE 是申请值，REPAIR 是算出来的差额',
    mode           VARCHAR(16)  NULL COMMENT '调账方式：COMPENSATE/REPAIR；本次改动前的老行为 NULL',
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

`point_flow.count` 的注释同时改为「本次变动积分，入账为正、人工扣减为负」——COMPENSATE 会写入负值，字段类型 `INT` 本来就允许。

流水侧幂等：COMPENSATE 写的流水 `message_id = point-adjust:<adjustNo>`，与订单入账共用 `uk_message_id`。REPAIR 不写流水。

## 5. 一次调账的写入顺序

先按 `adjustNo` 查审计表（连同 `mode`），命中就比对身份：一致才算重试、直接返回首次结果（覆盖绝大多数重复请求）；
不一致 409，一个字节都不改。未命中才进事务；并发撞唯一键后重查那条路径走同一套比对，否则并发窗口里塞进不同参数仍会被静默回放。

`COMPENSATE`：

1. `SELECT count FROM point_tbl WHERE point_code = ? FOR UPDATE` 锁账户行，得到 `balanceBefore`（行不存在按 0）。
2. `after = before + count`，`after < 0` → 409 回滚。
3. `UPDATE / INSERT point_tbl` 写 `after`。持有行锁，写绝对值安全；不用 `count = count + ?` 是因为要同时拿到改前改后。
4. `INSERT point_adjust`。
5. `INSERT point_flow(message_id = 'point-adjust:' + adjustNo, count = delta)`。

`REPAIR`：

1. 同样先锁账户行拿 `balanceBefore`。
2. `SELECT COALESCE(SUM(count), 0) FROM point_flow WHERE point_code = ?` 得到 `flowTotal`。
3. 相等 → 返回 `applied=false`，不写任何东西。
4. 不等 → `balanceAfter = flowTotal`；写 `point_tbl`；写 `point_adjust`（`count = flowTotal - balanceBefore`）；**不写流水**。

并发同号：第 4 步撞 `uk_adjust_no`，整笔事务回滚（余额也不会变）。`@Transactional` 方法内 catch 再查库不可靠（事务已 rollback-only），所以 service 用 `TransactionTemplate` 显式开事务，外层 catch `DuplicateKeyException` 再按 `adjustNo` 查回已提交结果。锁粒度只到单账户行，调账是人工低频操作，悲观锁比乐观重试省事，也与 `creditOnce` 的 `ON DUPLICATE KEY UPDATE` 天然互斥。

## 6. 与对账的闭环

`REPAIR` 成功后：`point_tbl.count` 被改成流水合计，下一轮对账该账户不再出现在不一致列表里，`athena.point.reconcile.last.mismatch` 回落——这是「告警恢复」的唯一正确方式；差异原因由 `point_adjust.reason` 留档，事后能把「对账报了什么」和「人怎么处理的」对起来。

`COMPENSATE` 不承担修账职责，只保证「账平的时候做完补偿仍然平」。

## 7. 指标

`athena.point.adjust`（Counter），标签 `result`：

- `applied` —— 真正改了余额；
- `duplicate` —— 幂等命中，未改动；
- `noop` —— REPAIR 时账已平，无需修复；
- `rejected` —— 余额不足或参数非法；
- `reused` —— 同一个 `adjustNo` 装了另一笔账，409。不混进 `duplicate`（那是真处理过，混进去命中率虚高），
  也不混进 `rejected`（那是 400 参数非法，混进去会让面板指向「人参数写错了」）。

不新增告警规则：调账是人工操作，次数本身不说明问题；异常排查看 `operator` 与 `reason` 日志。

## 8. 安全

服务内目前没有接口级鉴权（整个 point-service 都在内网）。因此：

- 调账接口**默认不装配**，生产只在需要时打开；
- 打开后必须确保网关不对公网暴露该路径，或由管理后台带身份调用；
- `operator` 由调用方传入，服务不校验真实性——责任在调用方，等接统一鉴权后再从令牌里取。

## 9. 测试与验收

| 测试类 | 覆盖点 |
| --- | --- |
| `PointAdjustServiceTest`（真实 MySQL） | 加分、扣分、余额不足 409、同号重试与并发同号只生效一次、参数与 mode 校验、COMPENSATE 不改变既有差额、REPAIR 修好余额差额、REPAIR 修孤儿流水、REPAIR 账已平为 noop、同号换账户/换金额/换模式 409、老行 `mode=NULL` 只比账户、审计行记下 `mode` |
| `PointAdjustHttpTest`（真实 Tomcat） | 200 + `Result` 形状、调账后流水可见、同号重试 `applied=false`、400/409、REPAIR 返回实际差额、同号换账户/换模式 409 |
| `PointAdjustControllerToggleTest` | 不配 `enabled` 时控制器不装配，配了才装配 |

验收标准：

1. COMPENSATE 每次成功都产生 `point_adjust` 与 `point_flow` 各一行，`balance_after` 与 `point_tbl` 一致。
2. 同一 `adjustNo` 调两次，余额只变一次，第二次 `applied=false` 且 `balanceAfter` 与第一次相同；
   换了账户/模式/金额则 409，余额、流水、审计三者都不动，指标记 `result=reused`。
3. REPAIR 修好差异后 `PointReconciler.reconcileOnce()` 返回 0；REPAIR 不新增流水。
4. 全量 `mvn -B -Pexamples,extensions clean install` 通过。

## 10. 不做的事

- 审批流、双人复核：需要工作流与审批人体系，现阶段人为控制靠 `operator` + 审计表。
- 「以余额为准补流水」的修复模式：`creditOnce` 与余额同事务，流水缺失在生产上不会出现；真出现说明有人删过流水，那是数据事故，不该用接口抹平。
- 批量调账 / Excel 导入：一次一条，批量请调用方循环并自带幂等键。
- 调账撤销接口：撤销就是一笔反向 COMPENSATE，用新 `adjustNo` 走同一接口，不引入「作废」状态。
- 冻结 / 有效期 / 扣减规则：属于积分域的业务模型，另起一件。
