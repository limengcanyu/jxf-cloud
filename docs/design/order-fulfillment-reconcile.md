# 订单侧履约对账

## 1. 目标

回答一个问题：**「我这笔单，库存到底扣了没有、扣得对不对」**。

库存侧已经能自证（`GET /stock/reconciler` 四条），但它答的是「这张表自己自洽吗」，
不是「某笔订单履约了吗」。订单落库、扣减失败、事务没回滚干净——这些都只有把两侧对起来才看得见。

## 2. 为什么必须跨服务，为什么由订单侧发起

`order_tbl` 在 `seata_order`，`stock_deduct` 在 `seata_stock`，两条 SQL join 不了。只有两条路：

| | 订单侧发起 | 库存侧发起 |
| --- | --- | --- |
| 看得见订单 | 是（本库） | 否（要反向查订单，又得跨库） |
| 看得见扣减 | 只能问 | 是（本库） |
| 结论的归属 | 「我的单有没有被履约」 | 「这些扣减是谁的」 |

选订单侧：**「我的单被履约了吗」本来就是订单自己的事**，而且订单侧已经有 Feign 客户端与熔断降级，
加一个只读查询接口的成本最低。

## 3. 为什么要给订单加 `kind`

`placePoint` 也往 `order_tbl` 插单，但它调的是积分服务、**不扣库存**（演示链路，见 README）。
如果对账假设「每笔订单都该有扣减」，所有积分单都会被报成「有单没扣」——一开始就是一片红，没人会看。

所以加一列 `kind`：

- `placeOrder` 写 `STOCK`，`placePoint` 写 `POINT`；
- **老数据是 `NULL`**，不参与判定，单独报一个 `unclassified` 计数。

不给老数据回填：从现有数据无法可靠区分两类单（商品码与积分码都是普通字符串），
猜出来的 `kind` 会让对账从此带着一批假账。宁可承认「这段历史判不了」，报个数出来。

DDL 只有这一句：

```sql
ALTER TABLE order_tbl ADD COLUMN kind VARCHAR(16) NULL COMMENT 'STOCK 扣库存 / POINT 走积分；NULL 是加列前的历史单';
```

## 4. 为什么不加 `created_at`、不按时间窗对账

对账关心的是「最近这批单履约了吗」，不是「三年来的历史账」。用主键键集分页就够了：

```sql
SELECT id, commodity_code, count, kind
  FROM order_tbl
 WHERE id <= ?
 ORDER BY id DESC
 LIMIT ?
```

- `id <= maxId` 是本轮的上界，`limit` 默认 500、上限 2000。多跑几轮就往前推，不需要时间列。
- 加 `created_at` 要回填、要维护，还会让人误以为「窗口外的单不重要」——实际上跑一次全量也只是一页页翻。

## 5. 库存侧的新只读端点

```http
POST /stock/deduct/query
{"deductNos": ["order-12", "order-13"]}
```

返回：

```json
{"code":"0","message":"ok","data":{"items":[
  {"deductNo":"order-12","commodityCode":"product-1","count":2,"ledgered":true}
]}}
```

- **不存在的号不返回**（不是返回 `null`）：调用方按「请求了但没有」判缺扣，语义干净。
- `ledgered` 顺手带出（`stock_ledger` 里有没有 `kind='OUT' AND ref_no=deductNo`）：一次往返就能把
  「扣了没记账」落到具体订单上，比再查一次账本便宜。
- 上限 200 个号、空数组 400、重复号去重（同一个号问两次没有意义，还会让 IN 列表变长）。
- 只读，不改任何表；关掉 `stock` 服务就是 503，对账侧按失败处理（见第 7 节）。

## 6. 三条检查 + 一个计数

| 检查 | 判据 | 意味着什么 |
| --- | --- | --- |
| `missing-deduct` | 订单在（`kind='STOCK'`），stock 说没有这个号 | 订单落了但库存没扣——**超卖风险，最严重** |
| `count-mismatch` | 两边都有，`count` 不同 | 扣错量；可能是重放到了别的单上，也可能是人工改过 |
| `not-ledgered` | 扣减在，`ledgered=false` | 扣了没记账，账本的自证从这里断掉 |
| `unclassified` | `kind IS NULL` 且 `id <= maxId` | 加列之前的历史单，**只报数，不判定** |

响应形态：

```json
{"checkedAt":"2026-12-23T19:00:00+08:00","fromId":1200,"toId":1700,"scanned":500,
 "maxMismatch":20,"unclassified":37,"total":3,
 "missingDeduct":[{"orderId":1502,"deductNo":"order-1502","commodityCode":"product-1","count":2}],
 "countMismatch":[{"orderId":1510,"deductNo":"order-1510","orderCount":3,"stockCount":2}],
 "notLedgered":[{"orderId":1520,"deductNo":"order-1520","commodityCode":"product-1","count":1}]}
```

`fromId`/`toId` 是本轮扫到的 id 区间（`toId` 更大、`fromId` 更小，因为倒序翻），
不给人「这一轮到底看了哪些单」的猜测空间。

## 7. 库存侧查不动时，这一轮算失败

Feign 降级、超时、stock 返回非 0——**整轮判失败**（`failed` 计数 + `success=false`），
不产出任何结论。绝不能把「查不到」当成「没有扣减」：熔断打开的那一分钟，
所有订单都会被报成超卖风险，值班被叫起来发现是假的，下次真出事就没人信了。

这与对账「只报告不修复」是同一条底线：宁可这次没结论，也不能给假结论。

## 8. 指标、告警、端点、调度

- 指标：`athena.order.reconcile.mismatch{check=missing-deduct|count-mismatch|not-ledgered}`（Counter）、
  `athena.order.reconcile.last.mismatch`（Gauge，最近一轮总数）、`athena.order.reconcile.failed`（Counter）。
- 告警：`AthenaOrderFulfillmentMismatch`（`last.mismatch > 0`，`for: 10m`，critical）——
  与库存对账同一个口径：持续不为 0 才叫，单轮抖一下不叫。
- 端点：`GET /order/reconciler`，始终可用（不依赖定时器开关），可带 `?limit=&maxId=`。
- 调度：`athena.order.reconcile.enabled` 默认 `false`，24h 一轮；`maxId` 不传就取当前最大 id。

## 9. 测试与验收

库存侧（`StockDeductQueryIntegrationTest`，真库 + 真 HTTP）：存在/不存在/`ledgered` 真假、
重复号去重、空数组 400、超 200 个号 400、不存在的商品不影响结果。

订单侧：

- `OrderReconcilerTest`（真 MySQL + 手写 Feign 桩）：三条检查各命中、`kind` 分组（POINT 不参与）、
  `unclassified` 计数、分页上界（`maxId` 透传）、批量切成 200 一片、
  **stock 调用失败时整轮失败且一条结论都不产出**、`maxMismatch` 截断；
- `OrderReconcilerIntegrationTest`（真 MySQL + 本地桩 HTTP 替 Feign）：正常单零误报、
  缺扣、数量不符、`ledgered=false`、旧单只计数、HTTP 形态与指标。

变异：

- 把「查不到」当场缺扣（去掉失败分支）→ 失败那条用例必须红；
- `kind <> 'STOCK'` 的判断去掉 → POINT 单被报成缺扣，分组那条必须红；
- 批量不切片（一次发 500 个号）→ 切片那条必须红。

## 10. 不做的事

- **不对账积分那条腿。** 积分入账走 `order-created` 事件（异步、有 outbox 与消费幂等），
  它的对账是「事件有没有被消费」，与本篇的「同步调用有没有生效」不是一类问题，混进来只会互相当噪音。
- **不做「有扣没单」。** 那要扫 `stock_deduct` 全表、再反向查订单，两头都跨库；
  库存侧的账本对账已经能发现「扣减没有账」，剩下的孤儿扣减由 `deduct_no` 前缀规律兜（`order-<id>` 前缀的号
  找不到订单时，人工一眼能看出来）。
- **不自动补扣、不自动改数量。** 缺扣自动补会直接造成超卖（那一笔可能已经在别处补过），
  数量不符时不知道该信哪边——必须人看。
- **不把对账结果落表。** 与库存对账同一理由：结论是当下的，落表就开始腐坏，还要人清理。
- **不做跨窗口的完整审计。** 一页 500 条、往前翻，够用；不做「全历史一次跑完」。

## 11. 开发记录

- **落地内容**：stock 侧 `StockDeductQueryRequest` / `StockDeductQueryResult` / `DeductQueryService` / `StockController.queryDeducts`；
  order 侧 `Order.kind` 与 `OrderServiceImpl` 的两处写值、`StockDeductQueryCommand` / `StockDeductQueryView`、
  `StockFeignClient.queryDeducts`（`StockFallbackFactory` 随之从 lambda 改成匿名实现两个方法）、
  `reconcile` 包六个类（`OrderReconcileProperties` / `OrderReconcileReport` / `OrderReconcileRepository` /
  `OrderReconciler` / `OrderReconcileScheduler` / `OrderReconcileConfiguration` / `OrderReconcilerController`）、
  `application.yml` 的 `athena.order.reconcile` 段、规则文件 `athena-order-reconcile.yml`。
- **`Result` 不是泛型**：`Feign` 侧只能声明 `Result`，`data` 落到 `LinkedHashMap`，
  所以 `OrderReconciler` 用 `ObjectMapper.convertValue(data, StockDeductQueryView.class)` 转成 record。
  第一版写成 `Result<StockDeductQueryView>` 编译不过——`Result` 的 `data` 是 `Object`，没有类型参数可写。
- **测试**：`OrderReconcilerTest` 19 例（真 MySQL + 手写 Feign 桩，桩返回的 `data` 是 `Map` 而不是 record，
  这样 `convertValue` 那条路才真的被测到）、`OrderReconcilerIntegrationTest` 3 例（完整上下文 + 真 MySQL +
  JDK HttpServer 冒充库存，验 `POST /stock/deduct/query` 的形态与 503 的语义）、`DeductQueryServiceTest` 8 例（真 MySQL）。
  设计稿第 9 节原写「Mockito」，实现改成真库：`Repository` 只有三条 SQL，mock 掉等于把 SQL 本身的可错处一起跳过。
  订单侧 40 → 62、库存侧 78 → 86，两模块全绿。
- **踩坑一**：`DELETE FROM order_tbl` 不会重置 `AUTO_INCREMENT`，用例里的 `order-1` 从第二例起就找不到单，
  五条断言一起红。`@BeforeEach` 里补 `ALTER TABLE order_tbl AUTO_INCREMENT = 1`。
- **踩坑二**：集成测试三个用例共享同一个熔断器，`库存 500` 那条把熔断打开后，后面两条全部短路成 503，
  报错长得像「对账坏了」。`@BeforeEach` 里 `getAllCircuitBreakers().forEach(reset)`——与
  `PlaceOrderDegradeIntegrationTest` 同一套做法。
- **变异（实测）**：
  1. 去掉 `if (item == null) { … continue; }` 里的 `continue`（缺扣继续往下判数量）→
     3 条红（`reportsMissingDeduct` / `truncatesDetailsButKeepsTotal` / `recordsMetrics`，都是拿 null 的 `Item` 读 `count()`）；
  2. 把 `if (!item.ledgered())` 加上「数量一致才判」的前置（即把两条检查改成互斥）→
     `reportsBothWhenCountDiffersAndNotLedgered` 红（`expected: <2> but was: <1>`）。
  两条说明「缺扣跳过」与「数量/记账独立判」都有用例兜着，不是顺手写对的。
