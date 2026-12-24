# 这张单到底扣了没（`GET /order/{id}/deduct`）

## 1. 目标

给客服/运营一个按订单主键单点问清的读口：**这一张单**扣没扣、扣了几个、账本记没记，一次答完，不依赖对账那批窗口。

现在能回答的三个地方都不合适：

- `GET /order/reconciler`（默认读缓存）：一轮最多扫 `limit` 笔（默认 500，上限 2000），每类不一致只留 `max-mismatch`（默认 20）条。**窗口外的单、被截断掉的单，在报告里查不到**，查不到不等于没问题；
- `GET /order/reconciler?live=true`：能现查，但整个响应是「最近一批」的汇总，为了看一张单要拖一批出来；
- `POST /stock/deduct/query`：问的是「这些号扣过没」，它不知道号对应哪张单，也不告诉你是哪条腿。

## 2. 现场

订单与扣减的对应关系是**可推导**的，不需要新表：下单时 `deductNo = "order-" + orderId`（`OrderReconciler.DEDUCT_NO_PREFIX`），`stock_ledger.ref_no` 存的就是这个号。所以「这张单」的问题只要三步：查订单行 → 拼号 → 问库存侧那一个号。

订单行还带一条腿的信息：`order_tbl.kind` 是 `STOCK` / `POINT` / `null`（加列之前的历史单）。`POINT` 单不走库存，`null` 单从商品码反推不出腿（商品码与积分码都是普通字符串），这两种单硬判「没扣」就是误报——对账报告里对它们只报个数（`unclassified`），判据也是这个道理。

## 3. 口径

`GET /order/{id}/deduct` → `Result<OrderDeductCheckView>`：

```json
{
  "orderId": 1024,
  "deductNo": "order-1024",
  "commodityCode": "P001",
  "orderCount": 3,
  "status": "DEDUCTED",
  "stockCount": 3,
  "ledgered": true,
  "checkedAt": "2026-12-24T15:02:11+08:00"
}
```

`status` 是闭集，按下面的顺序判：

| status | 条件 | 会不会问库存服务 |
| --- | --- | --- |
| `NOT_STOCK_ORDER` | `kind = POINT` | 不问 |
| `UNKNOWN_KIND` | `kind = null`（加列之前的历史单） | 不问 |
| `MISSING_DEDUCT` | 问了，库存侧没这一号 | 问 |
| `COUNT_MISMATCH` | 有这一号，但 `count` 与订单数量不同 | 问 |
| `NOT_LEDGERED` | 有这一号、数量也对，但 `ledgered=false` | 问 |
| `DEDUCTED` | 有这一号、数量对、账本也记了 | 问 |

三条规则：

1. **优先级就是表的顺序**，越靠前越根本：连扣都没扣，再说「数量不对」没有意义。视图只给一个 `status`，不返回「命中了哪几条」的数组——单笔问问题的人要的是一个结论，原始数字（`orderCount`/`stockCount`/`ledgered`）都在，够自己判断。
2. **`stockCount` 与 `ledgered` 在不问库存的两态下是 `null`**，不填 0：没问过就是没问过。
3. **库存服务查不动时返回 503，不给结论**。和对账现查同一个取舍（`order-fulfillment-reconcile.md` 第 5 节）：把「不知道」写成 `DEDUCTED` 比报错危险得多。

订单不存在 → 404（`id` 非法，≤0 → 400）。两种情况都不拿空视图冒充。

## 4. 为什么不给对账端点加 `orderId`，也不新开一张表

- **加参数**：对账端点的语义是「扫一批给结论」，带缓存、带游标回卷、带 `maxMismatch` 截断、带「上一轮失败也算一条记录」。给它加 `orderId` 会让同一个端点按参数变成两种东西——调用方分不清拿到的是「此刻这一单」还是「上一轮那批里的这一单」。单商品余额读口当时拒绝了同样的诱惑（`stock-balance-query.md` 第 4 节），这里保持一致。
- **新开表**（落一张 `order_deduct` 映射）：号是可推导的（`order-<id>`），落表等于把一份派生数据再存一遍，多一份要同步、要对账、会过期的东西，而它解决的问题是「查询」，不是「记录」。真需要落表的是「扣减请求本身的审计」，那是另一件事，不在这里顺手做。

## 5. 边界

- **只读**：不扣、不补、不改订单状态；
- **一次一个 `id`**：不做批量、不做「按用户查所有单」、不做分页；
- **一次 Feign 调用**：只问一个号，不预热、不缓存结果（单笔问题本就低频，缓存只会让答案变旧）；
- **不新增指标、不新增告警、不写审计表**：它是对账的补充读口，不是第六种检查。对账那边已有的 `AthenaOrderFulfillmentMismatch` 该响还是响；
- **`POINT` / `null` 单不调用库存服务**：省一次跨服务往返，也避免给库存侧送一个它根本不会有的号；
- **不支持按 `requestNo` 查**：`requestNo` 是幂等键不是主键，`order_request` 与 `order_tbl` 的对应要另一次查询，属于「按幂等键回溯」的另一件事。

## 6. 谁读谁写

- 读：客服、运营、值班（人，或人手里的脚本）。典型问句「客户说这单货没扣，到底扣了没」。
- 写：没人写。视图全部由「订单行 + 库存侧一次查询」现算，不落任何地方。订单行的 `kind` 由下单链路写入（已有行为，本件不改）。

## 7. 看得见吗

- `Result` 形态与其他端点一致，`code`/`message`/`data` 三段；404、400、503 都是 `Result` 错误体；
- 返回体带 `checkedAt`：回答的是「在几点几分的状态」。库存侧那一次查询与订单行读取之间有时间差，`checkedAt` 是这次查询真正发生的时刻，不是订单创建时刻；
- 不改 runbook 的「自定义端点 7 个」统计：那 7 个是运维/管理端点（`/actuator/*` 一类），这是业务端点，和 `/stock/deduct`、`/stock/balance` 一样不算在内。

## 8. 测试与验收

`OrderDeductCheckHttpTest`：真 MySQL + 真 Tomcat + JDK `HttpServer` 冒充库存服务（照 `OrderReconcilerIntegrationTest` 的桩法），6 条：

1. `kind=STOCK`，桩回 `count=3, ledgered=true` → 200、`status=DEDUCTED`、`deductNo=order-<id>`、`stockCount=3`；
2. 桩回空数组 → 200、`MISSING_DEDUCT`、`stockCount=null`；
3. 桩回 `count=2`（订单 3）→ 200、`COUNT_MISMATCH`；
4. 桩回 `count=3, ledgered=false` → 200、`NOT_LEDGERED`；
5. `kind=POINT` 与 `kind=null` 两张单 → 200、分别是 `NOT_STOCK_ORDER` / `UNKNOWN_KIND`，且**桩的请求计数没有增加**（证明没问库存）；
6. 不存在的 id → 404；桩回 500 或超时 → 503 且响应体是 `Result` 错误体。

反向变异两条：

- 把 `kind` 判断去掉、所有单都当 `STOCK` 判 → 第 5 条必须红；
- 把数量比较去掉、有号就判 `DEDUCTED` → 第 3 条必须红。

验收：`./scripts/verify.sh -m athena-order-service` 通过（order 95 → 101）；文档数字不改。

## 9. 不做的事

- 不做批量查、不做分页、不支持按 `requestNo` / 商品码 / 用户反查；
- 不落表、不加缓存、不加指标、不加告警、不写审计；
- 不自动补扣、不自动改单、不自动清账——发现不一致之后怎么办，仍然是人决定（与对账一致）；
- 不返回账本明细与流水（要看流水走 `/stock/reconciler` 或直接查库）；
- 不把 `kind=null` 的历史单「猜」成 `STOCK` 或 `POINT`：猜错就是一次误报，宁可给 `UNKNOWN_KIND`。

## 10. 开发记录

### 10.1 落地的类

- `dto/OrderDeductCheckView`：record + 嵌套枚举 `Status`（六个常量，序列化成常量名）。
- `reconcile/OrderDeductChecker`：查订单行 → 分腿 → 问库存一个号 → 组视图；503 与对账同一取舍。
- `reconcile/OrderDeductCheckController`：`GET /order/{id}/deduct`，单独一个控制器（不往
  `OrderReconcilerController` 里塞第四个依赖，那个控制器有测试在用的两参构造）。
- `reconcile/OrderReconcileRepository#findById`：顺手把行映射抽成 `ROW_MAPPER`，`findOrders` 一起用。
- `reconcile/OrderReconcileConfiguration`：`orderDeductChecker` 始终装配，不受 `athena.order.reconcile.enabled` 影响。
- `OrderDeductCheckHttpTest`：6 条，真 MySQL + 真 Tomcat + JDK `HttpServer` 冒充库存。

### 10.2 与设计的偏差

1. **`kind` 只要不是 `STOCK`/`POINT` 就判 `UNKNOWN_KIND`**：设计只写了「`null` 是历史单」，
   但这一列没有 CHECK 约束，写脏一个 `stock`（小写）就会掉进「既不是 STOCK 也不是 null」的缝里。
   现在所有非 `STOCK`/`POINT` 值统一进 `UNKNOWN_KIND` 并打一行 INFO，宁可说「判不了」也不误判。
2. **路径变量声明成 `String` 再在控制器里转 `Integer`**：直接声明 `Integer` 时，
   `/order/abc/deduct` 会在参数绑定阶段抛类型转换异常（500 级别），不是我们要的 400。
3. **`DEDUCT_NO_PREFIX` 与 `KIND_STOCK` 从 `private` 改成包级可见**：checker 要拼同一个号，
   复制一份常量就是给将来「两边前缀写歪」留口子。
4. **不新建 `OrderDeductCheckConfiguration`**：装配只有一行，放进已经管着这份仓储与 Feign 的
   `OrderReconcileConfiguration`，避免两个配置类互相引用同一个 `OrderReconcileRepository`。

### 10.3 变异验证（真跑）

- **变异 A**：两个分腿判断都改成 `if (false)`（所有单都当 `STOCK` 判）→
  `skipsNonStockOrders` 红（21.08 s，BUILD FAILURE），报的是「不归库存管的单，一个请求都不该往库存发」。
- **变异 B**：数量比较改成 `if (false)` → `reportsCountMismatch` 红（22.16 s，BUILD FAILURE）。
- 两个变异都只跑 `-Dtest='OrderDeductCheckHttpTest'`，改完立刻从 `/tmp/an37_checker.good` 还原。

### 10.4 验收数字

- `mvn -o -pl :athena-order-service test`：**101 条全绿**（95 → 101，正好 6 条）。
- `OrderDeductCheckHttpTest` 单独跑 6 条 22.89 s，模块里 21.40 s；同模块既有
  `OrderReconcilerIntegrationTest` 4 条、`OrderReconcilerTest` 22 条都没受影响。
- 跑完清容器：只删 `label=org.testcontainers=true` 且 `status=exited` 的，再 `docker volume prune -f`。

### 10.5 踩坑

- **桩里必须把请求体读掉**（`exchange.getRequestBody().readAllBytes()`）：不读就回响应，
  JDK `HttpServer` 与 Feign 之间会出现「连接被提前关闭」，表现为间歇性 503 而不是确定的结果。
- **熔断器是单例 bean**：`STOCK_FAILING` 那条把熔断打开后，后面的用例全部短路成 503。
  `@BeforeEach` 里对所有熔断器 `reset()`，否则用例顺序一变就红。
- **`order_tbl` 没有 `created_at`**：断言只能落在 `id` 上（`order-<id>`），别去猜时间。
