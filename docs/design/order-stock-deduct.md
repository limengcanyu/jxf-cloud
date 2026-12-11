# 下单链路接入库存幂等键（order-service）

## 1. 问题

`POST /stock/deduct` + `deductNo` 已经在 stock-service 落地，但下单链路还调老接口：

```java
@GetMapping("stock/deduct")
Result deduct(@RequestParam("commodityCode") String commodityCode, @RequestParam("count") Integer count);
```

这条老路径没有幂等键，而它恰好被最不能重复扣的链路使用。会重发的场景至少有三种：

- **Seata 分支重试**：`@GlobalTransactional` 的分支提交超时，TC 会重试同一分支；
- **Feign 读超时**：请求已到库存服务、响应在路上超时，Ribbon/Feign 层重发；
- **上游重试**：调用方（网关、外部系统）超时后重新下单。

前两种重发的是**同一个业务动作**，扣两次就是凭空少一批货，而账面上完全对得上——没人会发现。

## 2. 改法

**① Feign 客户端改成 POST，并带请求体。**

```java
@PostMapping("stock/deduct")
Result deduct(@RequestBody StockDeductCommand command);
```

`StockDeductCommand(deductNo, commodityCode, count)` 是订单服务自己的 record，字段与 stock-service 的 `StockDeductRequest` 一一对应，但**不共享类**：两个服务各自打包，共用 DTO 会让订单服务依赖库存服务的 jar。

**② 幂等键用订单主键**：`deductNo = "order-" + order.getId()`。

订单行先落库、主键回填，再发起扣减，所以键在调用时已经存在。选主键而不是 UUID 的理由：

- 同一次下单的重发自然拿到同一个键（重试走的是同一条订单记录）；
- 键与业务对象一一对应，出问题直接在 `stock_deduct` 里按 `order-<id>` 查得到对应订单；
- 不需要额外生成/存储幂等号。

主键拿不到（`insert` 后为 `null`，说明主键策略或表定义被改过）时直接抛 `IllegalStateException`，**宁可下单失败，也不要在没有幂等键的情况下扣库存**。

**③ 降级工厂跟着改签名**：`StockFallbackFactory` 从两个参数的 lambda 变成 `command -> degrade(cause)`，行为不变——熔断打开或超时仍然返回 503/504，本地事务随 `requireSuccess` 抛出的异常回滚。

**④ `applied=false` 当成功处理。** 幂等命中说明这批货已经扣过了，对下单来说就是「库存已经扣好」，`Result.code` 仍是 `0`，不需要额外分支。

## 3. 行为与边界

| 场景 | 结果 |
| --- | --- |
| 首次下单 | `stock_deduct` 插入成功 → 扣减 → 200，订单落库 |
| Seata 分支 / Feign 重发同一个订单 | 撞 `uk_deduct_no` → `applied=false` → 200，库存只扣一次 |
| 库存不足 | 库存服务 409 → `requireSuccess` 抛 503 → 订单与 outbox 一起回滚，幂等记录随库存服务事务回滚 |
| 库存服务熔断/超时 | 降级返回 503/504 → 同上回滚；重试时键相同，不会重复扣 |

## 4. 测试

- `OrderServiceImplTest`（4 例，Mockito）：落订单 → 捕获发给库存服务的 `StockDeductCommand`，断言 `deductNo="order-1001"`、`commodityCode`、`count`；`insert` 未回填主键时抛异常且**一次都没有调用库存服务**；降级 503 时抛 `ApiException` 且不发事件。
- `PlaceOrderDegradeIntegrationTest`（2 例，真实 MySQL + 真实 Feign + JDK `HttpServer` 桩）：正常下单 200、订单落库，并断言桩收到的是 **POST**、body 里 `deductNo="order-<刚插入的订单 id>"`、`commodityCode=p1`、`count=1`；库存连续 500 后熔断打开、订单回滚。桩记录 `lastMethod`/`lastBody`，所以「到底发了什么」是线上真实字节，不是 mock 的期望值。

有效性实测：把 `orderDeductNo` 临时改成 `"order-" + UUID.randomUUID()`（等于每次都用新键），`OrderServiceImplTest` 立刻报 `幂等键必须来自订单主键 ==> expected: <order-1001> but was: <order-e002b8ed-…>`。

## 5. 遗留

`GET /stock/deduct` 现在**没有任何调用方**了（订单服务是唯一一个）。它保留着只为老客户端兼容，且它本身不幂等——属于应该删掉的死代码，等确认没有外部调用方后单独提交删除（含 `StockDeductIntegrationTest` 里那条「GET 不幂等」的用例）。
