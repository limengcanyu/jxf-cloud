# 盘亏了只能改库（`POST /stock/adjust`）

## 1. 目标

`stock_ledger.kind` 定义了三种：`IN`（补货，第 41 件刚补上入口）、`OUT`（扣减）、`ADJUST`（调整）。`ADJUST` 至今**没有任何代码会写它**——盘点发现账面 95、实际 93，唯一的办法是 `UPDATE stock_tbl SET count = 93`，而这一改不写账本，账链立刻断，下一轮对账开始报「账实不符」，根因却是那次盘点没人记账。

与补货不同，调整是**人工动作**，必须回答三个问题：谁改的、为什么改、改之前是多少。所以它不只写账本，还要留一张凭据。

## 2. 现场

同一族里已经有完整先例：`PointAdjustService`（积分人工调账）。它做了四件事，这里照抄骨架、只换对象：

| 它做的事 | 为什么 | 这里对应 |
| --- | --- | --- |
| `point_adjust` 审计表（`adjust_no` 唯一） | 谁、为什么、改前改后 | `stock_adjust`，列同族 |
| `TransactionTemplate` 显式控制事务 | 撞幂等键后要**再查一次库**，同一事务里做不到（已 rollback-only） | 同 |
| 两种模式（`COMPENSATE` / `REPAIR`） | 补偿改两边、修复只改余额 | **不做**：库存只有一个数，没有「流水合计」可以当第二个口径（见 §5） |
| `adjustNo` 幂等 + 换参数 409 | 重发不能改两次，复用不能静默回放 | 同 |

## 3. 口径

`POST /stock/adjust`，请求体：

```json
{"adjustNo": "stocktake-20261224-01", "commodityCode": "product-1",
 "targetCount": 93, "reason": "月度盘点，实盘 93", "operator": "wangwu"}
```

**按「盘点出来的数」而不是「差多少」**：盘点现场数的是 93，不是 -2。差额由服务算，调用方不用先查当前库存——那一步在并发下也不可靠。

返回：

```json
{"adjustNo": "stocktake-20261224-01", "commodityCode": "product-1",
 "targetCount": 93, "delta": -2, "balanceBefore": 95, "balanceAfter": 93, "applied": true}
```

| 情况 | 结果 |
| --- | --- |
| 首次，`targetCount` ≠ 当前 | 库存置为 `targetCount`；`stock_adjust` 一行（含 `reason`/`operator`）；账本一行 `ADJUST` / `delta` / `balance_after=targetCount` / `ref_no=adjust-<adjustNo>`；`applied=true`，200 |
| `targetCount` == 当前 | `applied=false`、`delta=0`，**不写任何行**（`chk_ledger_delta` 也不允许 `ADJUST` 的 `delta=0`）；200 |
| 同一 `adjustNo` 重发，商品与目标数都对得上 | `applied=false`，返回首次的 `balanceBefore`/`balanceAfter`/`delta`，库存不变，200 |
| 同一 `adjustNo`、换了商品或目标数 | 409，库存不变 |
| 商品不存在 | 404 |
| 参数缺失 / `targetCount` <0 或 >1 000 000 / 超长 | 400 |

校验：`adjustNo`、`commodityCode`、`reason`、`operator` 去空白后非空，长度 64/64/200/64（与 `point_adjust` 的列宽一致）；`targetCount` 是 0..1 000 000——**下限是 0 而不是 1**：盘出来真的没有货，把库存调到 0 是正常动作。

## 4. 顺序

一次调整要动三张表，顺序由「什么时候才知道差额」决定：

```
① SELECT count FROM stock_tbl WHERE commodity_code = ? FOR UPDATE   -- 锁住这一行，拿到 before
② delta = target - before；delta == 0 → 直接 NOOP，一行都不写
③ INSERT stock_adjust(...)                                          -- 抢 adjust_no
④ UPDATE stock_tbl SET count = target                               -- 行锁还在手里
⑤ INSERT stock_ledger(kind=ADJUST, delta, balance_after=target, ref_no=adjust-<no>)
```

- ② 在 ③ 之前：否则「不用调」也会占掉一个 `adjustNo`，而占掉之后没有任何记录能解释它去哪儿了；
- ① 在 ③ 之前：`before` 必须锁内读，否则两个针对同一商品的调整会各自算出一个错的差额；
- ③ 在 ④ 之前：抢键失败时事务整体回滚，④ 的写入一起消失——不会出现「号占了、库存也改了、账没记」。

`@Transactional` 包住 ①②③④⑤，但**外层再包一层 `TransactionTemplate`**：撞唯一键之后要回到事务外重新查一次已提交的那笔再做判断，这在本事务里做不到（已被标记 rollback-only）。与 `PointAdjustService` 同一条理由，不新造写法。

## 5. 为什么不做「补偿 / 修复」两种模式

积分那边必须分两种，是因为积分有两个可对账的口径：余额、流水合计。补偿让两者同时动，修复以流水为准改余额。

库存只有一个权威数（`stock_tbl.count`）。「修复」在这里没有意义——拿账本最新 `balance_after` 去覆盖库存？那等于用账去覆盖实盘，而盘点本来就是因为账不可信才做的。所以只有一种语义：**把账面改成实盘，差额入账**。

## 6. 边界

- **只改库存与账本，不动扣减幂等表**：`stock_deduct` 记的是「谁扣过」，调整不改变任何一笔扣减的事实；
- **不批量**：一次一个商品。盘点表通常一次几十行，但那是盘点单的事，不是这个接口的事；
- **不加指标**：`athena.point.adjust` 那组计数在积分侧是因为调账很频繁；库存调整是低频人工动作，日志足够（要统计直接查 `stock_adjust`）；
- **不做审批流**：`operator` + `reason` 是凭据，不是流程；
- **不查列表**：`GET /stock/adjust` 留到有人真要翻历史时再说，先不占端点（`stock_adjust` 表自己就能查）；
- **不加锁表、不做预占**：`SELECT ... FOR UPDATE` 足够，锁的范围是一件商品的库存行。

## 7. 谁读谁写

- 写：盘点结束后由仓管/财务调一次，带自己的盘点单号；
- 读：`GET /stock/balance` 立刻能看到新数与 `consistent=true`；对账的账实、账链两条从这笔起继续成立（`ADJUST` 的 `delta` 与 `balance_after` 关系与其它两 kind 相同）。

## 8. 看得见吗

一次调整之后三处同时改：`stock_tbl.count` 是目标数、`stock_ledger` 多一行且 `balance_after` 是目标数、`stock_adjust` 里能查到 `operator` 与 `reason`。验收时先看余额读口的 `consistent`，再看账本那一行的 `ref_no` 是不是 `adjust-<单号>`。

## 9. 测试与验收

`StockAdjustHttpTest`（真 MySQL + 真 Tomcat，表用 `docs/sql/stock.sql` 建，含新表）：

1. 账面 95 盘点 93 → 200、`delta=-2`、`before=95`、`after=93`；库存 93；账本一行 `ADJUST|-2|93|adjust-…`；`stock_adjust` 一行且 `operator`/`reason` 与请求一致；
2. 账面 95 盘成 100 → `delta=+5`，库存 100；
3. 目标数与账面相同 → 200、`applied=false`、`delta=0`，账本与 `stock_adjust` 都没有新增行；
4. 同一号重发同参数 → 200、`applied=false`、返回首次的 `before/after`，库存不变、账本仍一行；
5. 同一号换目标数 → 409，库存不变；
6. 商品不存在 → 404，`stock_adjust` 与账本都没有行；
7. 参数错（`reason` 空、`operator` 空、`targetCount=-1`、超上限、`adjustNo` 空）→ 400，库存不变；
8. 调成 93 再扣 3 → 账链两笔相邻差等于各自 `delta`（93 → 90），余额 90。

反向变异两条：

- 去掉「`delta == 0` 直接 NOOP」→ 第 3 条必须红（会去写 `delta=0`，撞 `chk_ledger_delta`）；
- 重放分支不比参数（直接回放）→ 第 5 条必须红。

验收：`./scripts/verify.sh -m athena-stock-service` 全绿（stock 128 → 136）。

## 10. 不做的事

- 不做补偿/修复双模式（§5）；
- 不做审批、不做批量、不做盘点单、不做调整列表端点；
- 不加指标与告警、不加配置开关、不写第二张状态表；
- 不碰扣减与入库两条链（形状已经各定，见 `stock-inbound.md` 第 5 节）。