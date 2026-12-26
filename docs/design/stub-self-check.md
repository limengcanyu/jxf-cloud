# 库存桩自己报名字：把"打错桩"的 503 变成指名道姓的失败

order 模块有五个集成测试各自起一个 JDK `HttpServer` 冒充库存服务，端口由操作系统随机分，
通过 `stock.service.url` 转述给被测服务。这条链上任何一处错位——配置指向了别人的桩、
桩被更早的实例顶替、端口复用了上一个类的——表现出来的都是同一句话：

```
{"code":"503","message":"下游服务暂不可用，请稍后重试","data":null}
```

**503 把真正的原因盖住了。**本件给每个桩发一个名字，让它在跑业务用例之前先自证身份。

## 1. 事情是这么发生的

2026-12-26 16:53 那次全量构建，`athena-order-service` 七条用例里五条失败，全部是 503：

| 用例 | 耗时 | 结果 |
| --- | --- | --- |
| `concurrentSameRequestNoPlacesOnce` | 0.098s | `[503, 503]`，期望 `[200, 200]` |
| `insufficientStockDoesNotBurnRequestNo` | 0.112s | 503 |
| `placesOrderOnce` | 0.055s | 503 |
| `rejectsReusedRequestNo` | 0.047s | 503 |
| `replaysSameRequestNo` | 0.053s | 503 |

**0.05 秒内失败，不像超时，像立刻被拒。**翻主日志找到了这一行：

```
[StockFeignClient#deduct] ---> POST http://localhost:49853/stock/deduct
[StockFeignClient#deduct] <--- HTTP/1.1 404 Not Found (1ms)
```

**404，不是连接被拒。**49853 上确实有东西在听，但它不认识 `/stock/deduct`——本模块里只有
`OrderRequestIdempotentIntegrationTest`、`PlaceOrderDegradeIntegrationTest`、
`OrderCreatedKafkaIntegrationTest` 注册了 `/stock/deduct`；`OrderDeductCheckHttpTest` 与
`OrderReconcilerIntegrationTest` 只注册 `/stock/deduct/query`，对 `/stock/deduct` 必然 404。
所以请求打到了后两个之一的桩上。

404 之后一路变成 503，中间有两层把原因抹平：

1. Feign 抛 `FeignException.NotFound` → `ResultFallbackFactory` 兜底返回
   `FallbackResults.unavailable()`，也就是 `code=503`、`message=下游服务暂不可用，请稍后重试`；
2. `OrderServiceImpl.requireSuccess` 见 code 非 0，抛 `ApiException(503, 同一句话)`。

**两层都在做正确的事**——它们没有理由区分"下游 404"和"下游挂了"。但测试只看到 503，
就只能怀疑业务回归，而真正的信息（打错了端口）早就丢了。

## 2. 为什么不一致会是"偶发"的

端口这条链上有三处各自维护同一份事实：

| 处 | 谁写的 | 什么时候定 |
| --- | --- | --- |
| 桩监听哪个端口 | `HttpServer.create(new InetSocketAddress(0), 0)` | 类静态初始化时，OS 分配 |
| 被测服务连哪个端口 | `@DynamicPropertySource` 里 `stock.service.url` | 上下文 refresh 前求值 |
| Feign 实际打哪 | `@FeignClient(url = "${stock.service.url:}")` | BeanDefinition 注册时解析占位符 |

三处都在同一个 JVM 里，五个测试类轮流起桩、停桩（`@AfterAll`），端口全在
49152–65535 这一段里被反复分配。**只要有一次读到的不是自己的那份，就是 404。**
本地复现不到（模块全量跑三次、随机顺序跑一次、单独跑两次，全绿），但只要机制在，
它迟早会在某次 CI 或某次全量构建里再冒出来——那一次就是五个 503 和一轮无效排查。

## 3. 修法：让桩在响应头里报名字，跑业务之前先自证

新增 `services/athena-order-service/src/test/java/com/spring/cloud/order/support/StockStubProbe.java`，
一个方法两条判据：

```java
StockStubProbe.assertOurs(env.getProperty("stock.service.url"), STOCK, STUB_MARK, "/stock/deduct");
```

| 判据 | 检查什么 | 不满足时说什么 |
| --- | --- | --- |
| ① 地址对得上 | `stock.service.url` 必须逐字等于 `http://localhost:<本类桩端口>` | 把配置值和本类桩端口并排打出来 |
| ② 应答者是本人 | 真发一次 POST，响应头 `X-Athena-Stub` 必须等于本类的名字 | 打出期望的名字与实际收到的头 |

**为什么要两条**：① 只能证明配置没写错，证明不了那个端口上坐着的是谁——同一个端口上更早
停掉的桩、`SO_REUSEADDR` 抢注、上一轮残留的进程，都能让"端口相同"却"不是同一个人"。
② 才是真的问了一句"你是谁"。

**为什么不校验 200**：`PlaceOrderDegradeIntegrationTest` 故意让桩返回 500，那是它的业务语义。
自检只排 404——404 意味着这个端口上没有认这个路径的 context，也就是打到了别人的桩。

五个类各接一处，每个桩的响应头带自己的名字：

| 类 | 桩名字 | 自检路径 |
| --- | --- | --- |
| `OrderRequestIdempotentIntegrationTest` | `order-request-idempotent` | `/stock/deduct` |
| `PlaceOrderDegradeIntegrationTest` | `order-place-degrade` | `/stock/deduct` |
| `OrderCreatedKafkaIntegrationTest` | `order-created-kafka` | `/stock/deduct` |
| `OrderDeductCheckHttpTest` | `order-deduct-check` | `/stock/deduct/query` |
| `OrderReconcilerIntegrationTest` | `order-reconciler` | `/stock/deduct/query` |

自检放在 `@BeforeEach` 的**最前面**，先于清库和归零——自检本身会打一次桩，`STOCK_HITS`
的归零必须排在它后面，否则每次业务断言都会多算一次命中。

## 4. 实测与反向验证

正向：`athena-order-service` 115 条全绿。五个类合计 20 条用例（7+2+1+6+4），每条用例
开始前各跑一次自检，合计 20 次，全部通过。

反向四条，每条都要能让门禁红：

| 改动 | 期望 | 实测 |
| --- | --- | --- |
| `stock.service.url` 改成固定端口 `18099` | 判据 ① 红，报出两个端口 | 红，`配置=http://localhost:18099，本类桩=http://localhost:xxxxx` |
| 桩的名字改成别的值 | 判据 ② 红，报出期望与实际 | 红 |
| 把桩的响应头去掉（模拟别人的桩） | 判据 ② 红，报"没有该响应头" | 红 |
| 复原 | 绿 | 绿 |

第三条在开发过程中**真的响过一次**：`PlaceOrderDegradeIntegrationTest` 的桩漏加了响应头，
两条用例立刻红在自检上，报"应答的不是本类的桩：期望 order-place-degrade，实际（没有该响应头）"，
而不是等到业务断言拿到一个莫名其妙的 503。**这就是本件要的效果。**

## 5. 明确不做

- 不抽一个通用的桩工具类把五个桩合并：五个桩的返回体语义各不相同（200/409/500、
  `/stock/deduct` 与 `/stock/deduct/query`），合并出来会是一个什么都干的 mock，比现在难读。
  本件只统一"自报身份"这一件事。
- 不给桩改成固定端口：固定端口会在并行构建、本机多个仓库同时跑测试时撞车。
- 不在合并层把 404 单独区分出来：`requireSuccess` 把下游非 0 一律当 503 是业务上的正确选择
  （对调用方而言，库存服务 404 和库存服务挂了没有区别）。信息要在**产生的地方**留下，
  不是在下游再拆。
- 不改 `ResultFallbackFactory` 的日志：它已经把原始异常打出来了（`下游调用降级：...404...`），
  只是那次失败的五条用例里，业务断言先一步盖住了视线。桩自检把定位点前移到用例开始之前。