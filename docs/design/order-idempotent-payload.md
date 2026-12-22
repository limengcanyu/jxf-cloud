# 幂等键被复用、请求体却变了

> 状态：设计（未开发）。业务侧第一件，`athena-order-service`。

## 1. 问题

`POST /order/placeOrder` 的幂等是这样做的：

1. 先往 `order_request` 插一行 `request_no`——插进去就是「我受理了这笔」；
2. 撞唯一键说明这笔之前受理过，`replay()` 按 `request_no` 读回原订单，`duplicated=true` 原样返回；
3. 库存与事件都不动。

这解决的是「同一笔请求被重发」，但没管「同一个 `requestNo` 装了两笔不同的请求」。现在的行为是：

- 客户端第一次 `{requestNo: R, commodityCode: A, count: 1}` → 下单成功，订单 42；
- 客户端第二次 `{requestNo: R, commodityCode: B, count: 3}` → **200「下单成功」，返回订单 42**。

库存没多扣、事件没多发，这部分是对的；错的是**答案**：调用方以为 B×3 下成了，实际是 A×1。
批量导入的脚本按行号当流水号、重试逻辑把 `requestNo` 复制粘贴、前端改了商品没换幂等键——
都会走到这条路上，而且不会报错，只会在对账时发现数量不对、再去翻日志。

## 2. 口径

**`requestNo` 是一笔请求的身份，不是随便一个去重 token。** 同一个键必须对应同一份业务参数；
参数变了，就不能再用「重放」来回答。

- 参数一致 → 维持现状：`duplicated=true`、返回原订单、不碰库存和事件。
- 参数不一致 → `409`，文案说清「同一个 `requestNo` 之前下的是另一笔」，不回滚已存在的订单、
  不动库存、不发事件、不插新订单。
- 只给 `requestNo` 换了个「更新后的数量」也不能当作「改单」——改单是另一件事，这里不做。

## 3. 比较什么

`userId`、`commodityCode`、`count` 三项，直接 `Objects.equals` 比：

- 三项在进入 `claim()` 之前都已经校验过（非空、正整数），所以不存在「一边 null 一边有值」的合法组合；
- 不比 `money`：它是 `count × 单价` 派生出来的，比它等于比 `count`；
- 不存「请求体指纹」列：那要加列、迁移、给老数据回填，而这三项就是业务身份，比较成本是零。

比较放在 `replay()` 里、`FOR UPDATE` 读到原订单之后：此时读到的是已提交的最终订单
（`REPEATABLE READ` 下普通 SELECT 可能看不见并发那笔，这也是原来就用当前读的原因）。

## 4. 边界

- **in-flight**（`order_request` 有行但 `order_id` 还是 null）：仍是原来的 409「正在处理，请稍后重试」，
  与参数是否一致无关——还没订单可比。
- **订单行被删**（幂等记录指向的订单查不到）：仍是 `IllegalStateException`，这是数据损坏，不该伪装成 4xx。
- `placePoint` 那条路没有 `requestNo`，不涉及。

## 5. 指标

新增拒绝原因 `athena.order.request.rejected{reason="request-no-reused"}`：

- 这是**客户端 bug**，与 `in-flight-conflict`（并发、稍后重试就能成）不是一回事，混在一起
  会让「是不是有人在复用键」这个问题答不出来；
- 拒绝原因从八种变九种，`OrderRejectionMetrics` 的类注释与
  [拒绝原因计数](order-rejection-metrics.md) 的表格同步。

## 6. 不做

- 不做「同键不同参 → 自动按新参数再下一单」（那是绕过幂等，等于没有幂等键）；
- 不做「宽松模式：只比商品不比数量」；
- 不在这一件里动库存侧：`POST /stock/deduct` 的 `deductNo` 有同样的问题
  （同键不同数量会被当成重放、`applied=false` 返回），但它是另一个模块、另一套表，单独一件做。

## 7. 验证计划

1. **单测**（`OrderServiceImplTest`）：
   - 三项任一不同（`userId` / `commodityCode` / `count`）→ 409、reason 是 `request-no-reused`、
     `stockFeignClient.deduct` 与 outbox 一次都没被调；
   - 三项全同 → 仍是 `duplicated=true`、返回原订单、不扣库存；
   - in-flight（`order_id` 为 null）→ 仍是 `in-flight-conflict`，不被新分支抢走。
2. **IT**（`OrderRequestIdempotentIntegrationTest`，真库真 HTTP）：
   - 同参重放 → 同一个 `orderId`、库里一张单、库存只扣一次；
   - 改 `count` 重放 → 409、库里仍只有一张单、库存数量没变；再改回原参数重放 → 又能拿到原单（键没被污染）。
3. **变异**：① 去掉三项比较 → 单测红（409 那条变成 200）；② reason 写成 `in-flight-conflict` → 单测红。

## 8. 已开发并测过

- 服务端：`OrderServiceImpl.replay` 多收三个参数（已校验过的 `userId`/`commodityCode`/`count`），
  `FOR UPDATE` 读到订单后比一次，不同就 `409` + `request-no-reused`；`OrderRejectionMetrics`
  加常量、注释八种 → 九种。
- 单测 `rejectsReusedRequestNo`（`OrderServiceImplTest`，10 → 11 条）：用户、商品、数量各改一处
  都 409、文案含「同一个 requestNo」、`request-no-reused` 记三次、`in-flight-conflict` 一次没记、
  订单不落、库存不扣、事件不发。已有的重放用例（三项全同）与 in-flight 用例不变、照旧绿。
- IT `rejectsReusedRequestNo`（`OrderRequestIdempotentIntegrationTest`，6 → 7 条）：先下 `R-7`，
  再把数量改成 3 → 409 且库里仍一张单、库存仍只扣一次；换商品再来一次 → 同样 409；
  最后用原参数重放 → `duplicated=true`、还是那张单，键没被污染。
- 变异两条各自被抓：① 比较那行改成 `if (false)` → 单测红；② `reason` 换回 `in-flight-conflict`
  → 单测红（`times(3)` 与 `never()` 同时说话）。
- 结果：`OrderServiceImplTest` 11 条、`OrderRequestIdempotentIntegrationTest` 7 条全绿。
