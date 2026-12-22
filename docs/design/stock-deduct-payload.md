# 库存扣减：同一个 deductNo 换了商品或数量

> 状态：设计（未开发）。业务侧第二件，`athena-stock-service`。承接
> [订单侧那件](order-idempotent-payload.md)：同一类问题，另一套表。

## 1. 问题

`POST /stock/deduct` 的幂等靠 `stock_deduct.uk_deduct_no`：

1. 先插 `deduct_no`（连同 `commodity_code`、`count`）；
2. 撞唯一键说明扣过，**读出上次那条记录**，返回 `applied=false`，库存一动不动。

问题在「读出上次那条」之后没有比对：调用方第二次拿同一个 `deductNo` 来说
「`product-2` 扣 5」，返回的却是 `product-1` 扣 1 的记录 + `applied=false`。
调用方看到的是「这次没扣，因为之前扣过」，但**之前扣的不是这一笔**——它以为 `product-2` 已经扣过了，
实际库存里 `product-2` 一点没动、`product-1` 被扣了一次。

订单侧用 `order-<id>` 当 `deductNo`，正常链路撞上的概率低；但这条接口是开放的，
批量对账脚本、压测工具、手工 `curl` 都可能复用键。和订单侧一样，这不会报错，只会在对账时炸。

## 2. 口径

**`deductNo` 是一笔扣减的身份。** 同一个键必须对应同一份 `commodityCode` + `count`：

- 一致 → 维持现状：`applied=false`、返回上次那条记录、库存不动；
- 不一致 → `409`，新 reason `deduct-no-reused`，库存不动、不返回「假的重放结果」；
  已存在的 `stock_deduct` 行保持原样（它是原始那笔的凭证，不能改也不能删）。

## 3. 比较什么

`commodity_code` 与 `count` 两项，都在 `stock_deduct` 里已有列，**不需要加列、不需要迁移**。
`created_at` 不比（时间不是身份）。比的是记录里的值 vs 本次请求已校验过的值。

比较放在 `findByDeductNo` 之后：撞键时那行一定已经提交（唯一键冲突意味着对方事务已提交），
读到的就是最终记录。

## 4. 指标

- 新增 `athena.stock.deduct.rejected{reason="deduct-no-reused"}`，闭集六种 → 七种；
- **不计**入 `athena.stock.deduct.applied`：那条指标回答「扣了还是跳过了」，键复用既不是扣成功
  也不是合法跳过，计进去会让 skip 率虚高。这一点与订单侧「键复用记拒绝、不记成功」一致。

## 5. 不做

- 不加列、不存请求体指纹：`commodity_code` 与 `count` 就是身份；
- 不做「同键不同参 → 按新参数补扣一次」（那等于绕过幂等）；
- 不改订单侧的 `order-<id>` 生成方式；不改归档任务（归档只删 `stock_deduct` 老行，
  与本次语义无关）。

## 6. 验证计划

1. **单测**（`StockServiceImplTest`）：
   - 撞键且 `commodityCode` 不同 → 409、reason `deduct-no-reused`、`applied` 指标一次没记、
     `stockMapper.deduct` 没被调；
   - 撞键且 `count` 不同 → 同上；
   - 撞键且两项一致 → 仍是 `applied=false` 的重放、记 `SKIPPED`（现有行为不许回退）。
2. **IT**（`StockDeductIntegrationTest`，真库真 HTTP）：
   - 首次扣 `product-1` × 1 → `applied=true`、库存减 1；
   - 同参重放 → `applied=false`、库存不再减；
   - 同键换 `product-3` 或改数量 → 409、库存不动、`stock_deduct` 仍只有一行；
   - 再换回原参数 → 又是 `applied=false`，凭证没被污染。
3. **变异**：① 去掉比对 → 单测与 IT 都红；② reason 写成 `invalid-deduct-no` → 单测红。