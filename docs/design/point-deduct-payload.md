# 积分扣减：同一个 deductNo 换了账户或数量

> 状态：已开发并测过（单测 9 条、HTTP 5 条全绿）。业务侧第三件，`athena-point-service`。承接
> [同一个 deductNo 换了商品或数量](stock-deduct-payload.md)：同一类问题，第三套表。

## 1. 问题

`POST /point/deduct` 的幂等靠 `point_flow.uk_message_id`，键是 `point-deduct:<deductNo>`：

1. 先插一条负数流水拿住键；
2. 撞唯一键说明这单处理过，`findDeductedFlow(deductNo)` 读出**上次那条流水**，
   返回 `applied=false` + 上次的 `pointCode`/`count`/`balance`，余额一分没动。

问题在「读出上次那条」之后没有比对：调用方拿同一个 `deductNo` 来说「`point-b` 扣 30」，
返回的却是「`point-a` 扣 10、applied=false」。调用方看到「这单已经扣过了」，就以为
`point-b` 那 30 分已经扣掉——实际 `point-b` 一分没动，`point-a` 被扣了 10 分。
这不是报错，是对账时才发现的账不平。

积分扣减比库存更直接：扣的是用户资产，静默算错一笔，用户看到的就是积分对不上。

## 2. 口径

**`deductNo` 是一笔扣减的身份。** 同一个键必须对应同一份 `pointCode` + `count`：

- 一致 → 维持现状：`applied=false`、返回上次那条流水、余额不动；
- 不一致 → `409`，`result=reused`，余额不动、不返回「假的重放结果」；
  已有 `point_flow` 行保持原样（它是原始那笔的凭证，不能改也不能删）。

`orderId` 不比：它是这笔扣减的来源标注（哪张订单触发的），不是身份。
同一笔扣减重发时调用方把 `orderId` 弄丢了，不该因此判成「换了参数」——
原先那次已经扣过，返回原结果是对的。

## 3. 比较什么

`point_flow.point_code` 与 `point_flow.count` 两项，`findDeductedFlow` 现在就已经把它们读出来了
（`DeductedFlow(pointCode, count)`，`count` 已从负值取反成正数），**只多加一次比较，不改 SQL、不加列**。

比较放在 `findDeductedFlow` 之后：撞键意味着对方事务已提交，读到的就是最终凭证。

## 4. 指标

`athena.point.deduct{result=…}` 闭集四种 → 五种，新增：

- `reused` —— 键被复用但参数变了（409）。

为什么不复用已有的三个值：

- 不是 `applied`：一分没扣；
- 不是 `duplicate`：`duplicate` 是「这单确实处理过」，这里是「键里装的是另一单」，
  混进去会让幂等命中率虚高，看起来像调用方在正常重试；
- 不是 `rejected`：`rejected` 目前专指参数非法（400），把 409 混进去，
  面板上「调用方参数写错」会突然涨，指向错误的方向。

## 5. 不做

- 不加列、不存请求体指纹：`pointCode` + `count` 就是身份；
- 不做「同键不同参 → 按新参数补扣一次」（那等于绕过幂等）；
- 不改 `point-deduct:` 前缀的拼法，不改扣减的批次消耗顺序；
- 不改入账侧（`creditOnce` 撞的是消息 id，重发就是同一份消息，不存在这个问题）。

## 6. 验证计划

1. **单测/IT**（`PointDeductServiceTest`，真实 MySQL）：
   - 撞键且 `pointCode` 不同 → 409、`result=reused` +1、`duplicate` 不涨、余额两户都不动、流水仍一条；
   - 撞键且 `count` 不同 → 同上；
   - 撞键且两项一致 → 仍是 `applied=false` 重放、`result=duplicate` +1（现有行为不许回退）。
2. **HTTP**（`PointDeductHttpTest`，真实 Tomcat）：同键换账户/数量各 409，响应体不夹带上一次的
   `pointCode`，换回原参数仍是 `applied=false`。
3. **变异**：① 只比 `pointCode` 不比 `count` → 单测红；② `result` 记成 `duplicate` → 单测红。

## 7. 已开发并测过

- `PointDeductService`：撞键分支在 `findDeductedFlow` 之后比 `pointCode` 与 `count`，
  任一不同就 `reusedCounter.increment()` + `409`，文案
  「同一个 deductNo 之前扣的是另一笔（账户或数量不同），请换一个 deductNo」；`orderId` 不比。
- `athena.point.deduct{result=…}` 闭集四种 → 五种（新增 `reused`）。
- `PointDeductServiceTest` 8 → 9 条：新增 `rejectsReusedDeductNo`，换账户与改数量各走一次
  （`result=reused` 记 2、`duplicate` 0、`applied` 1、两户余额不动、`point_flow` 仍一条）。
  为读另一个账户余额补了 `balanceOf(code)`。
- `PointDeductHttpTest` 4 → 5 条：真 Tomcat 验「换账户 409 → 改数量 409 → 余额 80 不动 →
  另一账户没有账户行 → 换回原参数 200 且 `applied=false`」，并断言 409 的 `message` 带「同一个 deductNo」。
- 变异：① 只比 `pointCode` 不比 `count` → 单测红；② `reused` 记成 `duplicate` → 单测红。
