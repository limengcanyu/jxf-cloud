# 下单拒绝原因计数（`athena.order.request.rejected`）

## 1. 问题

`POST /order/placeOrder` 的拒绝有九种来源，HTTP 状态码只有三个（400 / 409 / 503）：

| 情形 | 现在看到的现象 |
| --- | --- |
| 请求体为空、`requestNo` 缺失或超长 | 400 |
| `userId` 空白或超长 | 400 |
| `commodityCode` 空白或超长 | 400 |
| `count` 缺失或 < 1 | 400 |
| 同一 `requestNo` 正在处理（幂等记录还没回填 `orderId`） | 409 |
| 同一 `requestNo` 装的是另一笔（用户、商品或数量不同） | 409 |
| 库存不足（下游 409） | 503 |
| 库存/积分服务不可用（熔断、超时、5xx） | 503 |

「400 突然变多」和「503 突然变多」都只能靠翻日志确认是哪个字段在错，或者等客服反馈。加一个 `reason` 维度之后，可以直接回答「是不是某个客户端一直发错 `requestNo`」这类问题，而且告警能按原因分级。

## 2. 口径

| 决定 | 值 |
| --- | --- |
| 指标 | `athena.order.request.rejected`（Counter，Prometheus 里 `..._total`） |
| 标签 | `reason`，九值闭集（下表） |
| 计数点 | **抛出 `ApiException` 之前**，与 HTTP 响应一一对应 |
| 不计数 | 幂等重放成功、`IllegalStateException`（主键未回填等内部错误） |

| `reason` | 触发条件 | HTTP |
| --- | --- | --- |
| `invalid-body` | 请求体为空 | 400 |
| `invalid-request-no` | `requestNo` 空白或超 64 字符 | 400 |
| `invalid-user` | `userId` 空白或超 64 字符 | 400 |
| `invalid-commodity` | `commodityCode` 空白或超 64 字符 | 400 |
| `invalid-count` | `count` 缺失或 < 1 | 400 |
| `in-flight-conflict` | 撞唯一键但幂等记录还没回填 `orderId` | 409 |
| `request-no-reused` | 撞唯一键且原订单的用户/商品/数量与本次不同 | 409 |
| `stock-insufficient` | 库存服务返回 `409` | 503 |
| `downstream-unavailable` | 库存/积分返回其它非成功码，或为 `null` | 503 |

**为什么是九值闭集而不是「把 message 当标签」**：message 里带字段值和长度（`requestNo 最长 64 个字符`），甚至是下游透传的文案，基数无界。`reason` 由代码在抛出点显式指定，和 `ApiException` 文案解耦——文案改了不影响指标。

**为什么键复用要和 in-flight 分开**：`in-flight-conflict` 是并发——同一笔请求撞在一起，稍后重试就能成；`request-no-reused` 是调用方 bug——键里装的是另一笔，重试一万次都还是 409，要换键。混在一起，「是不是有人在复用 requestNo」这个问题就永远被并发噪声盖住。

**为什么库存不足要和下游不可用分开**：两者的处置完全不同。库存不足是业务结果（补货后同一个 `requestNo` 还能重试），下游不可用是故障（重试有风险）。混在 503 里，告警会同时被「客户下单量大于库存」和「库存服务挂了」触发，等于没有告警。

**为什么幂等重放不计数**：重放是成功路径（`code=200` + `duplicated=true`），把它计成「拒绝」会让这个指标失去意义——它回答的是「有多少请求被挡回去了」。

## 3. 改动

- 新增 `service/metrics/OrderRejectionMetrics`：`ConcurrentHashMap<reason, Counter>` 缓存，与 `DownstreamFailureMetrics` 同一套写法；`reason` 常量集中在这个类里，避免字符串散落在 service 里拼错。
- `OrderServiceImpl`：
  - `requireText` 增加一个 `reason` 参数（三个字段各自不同），在抛 400 之前计数；
  - `request == null`、`count < 1` 两处直接计数；
  - `replay` 的 409 分支计数 `in-flight-conflict`；
  - `requireSuccess(Result, boolean stockDeduct)`：`409` 且来自库存 → `stock-insufficient`，其余 → `downstream-unavailable`。
- 计数与抛异常写在同一个方法里（`rejectXxx` 风格），不另起切面：异常里没有结构化字段，靠文案反解 reason 是最脆的做法。

## 4. 测试

- `OrderServiceImplTest`（纯 Mockito，`@Mock OrderRejectionMetrics`）：
  - 四个参数校验分支各计一次对应 reason；
  - 库存返回 409 → `stock-insufficient`；
  - 库存返回 `null` 或 5xx → `downstream-unavailable`；
  - 幂等重放成功时**不**计数。
- `OrderRejectionMetricsTest`：同一 reason 两次累加到 2、不同 reason 两条 series。
- `PlaceOrderDegradeIntegrationTest`：真实上下文里断言 `reason=downstream-unavailable` 有增量，证明 bean 装配与 Micrometer 接线都对（纯 Mockito 测不到这层）。

## 5. 取舍

- 不做按 `userId`/`commodityCode` 的标签：那是有界度不可控的业务维度，需要时去日志查。
- 不给 `invalid-*` 合一个总标签：四个字段的修复动作不同（客户端改字段 vs 改校验），合起来就退化成「400 变多」。
- 不加告警：拒绝原因的正常分布取决于业务（例如大促时库存不足必然上升），阈值应由使用方按自身基线配；这里只提供分子。
