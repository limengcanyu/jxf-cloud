# 积分调账：审计补 mode，以及同一个 adjustNo 换了参数

> 状态：设计（未开发）。业务侧第四件，`athena-point-service`。承接
> [同一个 deductNo 换了账户或数量](point-deduct-payload.md)：同一族问题，但调账多一个
> 「模式」维度，光靠现有的四列判不出来。

先说清上一件之后的一个说法：`stock_deduct` 里**没有** `order_id` 列，`POST /stock/deduct`
的请求体也只有 `{deductNo, commodityCode, count}`。所以「同一张订单换一个 `deductNo` 扣两次」
在库存侧根本观察不到，要做就得改接口和表——不是同一类问题，不在这一族里，这里也不做。

## 1. 问题

`POST /point/adjust` 的幂等靠 `point_adjust.uk_adjust_no`，撞键时直接返回首次结果，`applied=false`：

```java
PointAdjustResult existing = repository.findByAdjustNo(req.adjustNo());
if (existing != null) { return existing; }   // 只回放，不比参数
```

两个毛病：

1. **参数不复核**：同一个 `adjustNo` 换成另一个账户、另一个金额、甚至另一种模式，
   返回的都是首次那笔的结果。人看到「applied=false、余额 XX」，以为这次也处理了，
   实际这次一分没动。
2. **审计行看不出模式**：`point_adjust` 存 `count`，而 `count` 的语义随模式变——
   `COMPENSATE` 是申请值，`REPAIR` 是这轮算出来的差额。事后看一行审计记录，
   分不出这次是「业务补偿」还是「对账修复」，而这正是复盘时最想知道的。

第二个毛病也是第一个毛病修不掉的原因：手里没有模式，就没法判断「这次和上次是不是同一件事」。

## 2. 口径

**`adjustNo` 是一笔调账的身份。** 身份由三样确定：

| 字段 | 是否身份 | 说明 |
| --- | --- | --- |
| `pointCode` | 是 | 调谁的账，换了人必然不是同一笔 |
| `mode` | 是 | 补偿与修复语义完全不同，换了模式必然不是同一笔 |
| `count` | **仅 `COMPENSATE` 时是** | 补偿模式下它就是申请值；`REPAIR` 模式下请求里 `count` 必须为空/0，存的是差额，不是身份 |
| `reason` / `operator` | 否 | 备注与留痕，同一个人重发时可能改措辞 |

命中时：一致 → 维持现状（返回首次结果、`applied=false`、`result=duplicate`）；
不一致 → `409`，文案「同一个 adjustNo 之前调的是另一笔（账户、模式或金额不同），请换一个 adjustNo」，
指标 `result=reused`。审计行一个字节都不改。

## 3. 加一列 mode

新增 `point_adjust.mode VARCHAR(16) NULL`：

- 新写入的行总是带上（`COMPENSATE` / `REPAIR`）；
- **老行为 NULL**，且不做回填：老行的 `count` 语义按当时的代码推断不可靠（`REPAIR` 早于本次改动就存在），
  硬猜会把「修复」标成「补偿」，比留空更坏；
- 命中时若库里 `mode` 为 NULL，**只比 `pointCode`**，不判 `count` 与模式——
  老行语义不可考，宁可放过一次，也不误伤一个合法重试。

迁移（已上线的库手工执行一次；新装由 `docs/sql/point.sql` 建）：

```sql
ALTER TABLE point_adjust
    ADD COLUMN mode VARCHAR(16) NULL COMMENT '调账方式：COMPENSATE/REPAIR；本次改动前的老行为 NULL';
```

并发同号那条路径（`DuplicateKeyException` 之后重新查库）走**同一套比对**，
否则并发窗口里塞进不同参数仍然会被静默回放。

## 4. 指标

`athena.point.adjust{result=…}` 闭集四种 → 五种，新增 `reused`：

- 不是 `duplicate`：那是「这单确实处理过」，这里是键里装的是另一单，混进去命中率虚高；
- 不是 `rejected`：`rejected` 专指参数非法（400），409 混进去会让面板指向「人参数写错了」；
- 不是 `noop`：`noop` 是 REPAIR 发现账已平，属于正常业务结果。

## 5. 不做

- 不回填老行 `mode`；
- 不把 `mode` 加进 `/point/adjust` 的响应与列表（对外契约另起一件，先让库里有真值）；
- 不允许「同号不同参就按新参数再调一次」——那等于绕过幂等；
- 不改 `point-adjust:` / `point-repair:` 两个流水前缀。

## 6. 验证计划

1. **单测/IT**（`PointAdjustServiceTest`，真实 MySQL）：
   - 同号换账户 → 409、`result=reused`、两个账户余额都不动、审计仍一行；
   - 同号换金额（COMPENSATE）→ 409；
   - 同号换模式（COMPENSATE → REPAIR）→ 409；
   - 同号同参重发 → 仍是 `applied=false`、`result=duplicate`；
   - 老行（`mode` 为 NULL）同号换金额 → **不**报 409（只比账户），并仍按重放返回。
2. **HTTP**（`PointAdjustHttpTest`，真实 Tomcat）：换账户 409、换模式 409，
   换回原参数 200 且 `applied=false`。
3. **变异**：① 去掉 `mode` 比较 → 换模式那条红；② `reused` 记成 `duplicate` → 单测红。

## 7. 已开发并测过（2026-12-22）

- `docs/sql/point.sql`：`point_adjust` 加 `mode VARCHAR(16) NULL`（已上线的库按第 3 节手工 `ALTER` 一次）。
- `PointAdjustRepository`：`findByAdjustNo` → `findStored`（多读 `mode`，返回 `StoredAdjust`），
  `insertAdjust` 多一个 `mode` 参数；`PointAdjustResult` 未动，对外契约不变。
- `PointAdjustService`：命中与并发两条路径都先 `ensureSameAdjust`；新增 `reusedCounter`；
  两处 `insertAdjust` 分别写 `MODE_COMPENSATE` / `MODE_REPAIR`。
- 测试：`PointAdjustServiceTest` 10 → 13 条、`PointAdjustHttpTest` 5 → 7 条，模块全量 **118 → 123** 条全绿。
- 变异两条各自被抓（见第 6 节第 3 点）。
