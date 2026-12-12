# 下单入口幂等（order-service，`requestNo`）

## 1. 问题

库存侧已经按订单号幂等了：同一笔订单重发只会扣一次。但**入口**还没幂等：

- 用户双击提交、前端按钮没禁用；
- 网关/Nginx 读超时后重发；
- 移动端弱网重试。

这些都会让 `POST /order/placeOrder` 执行两遍，产生**两笔订单**。两笔订单的 id 不同，`deductNo` 也就不同，库存侧的去重一点用都没有——货真真切切少了两份。库存幂等的前提是「同一笔业务只有一个单号」，而单号本身就是下单动作生成的，所以必须在最上游先把「同一次请求」认出来。

## 2. 口径

| 决定 | 值 |
| --- | --- |
| 幂等键 | `requestNo`，调用方生成（前端 `uuid`、网关 `X-Request-Id`），必填、最长 64 |
| 落点 | 新表 `order_request`，`uk_request_no` 唯一键；先占号再落单 |
| 重发返回 | 200，`duplicated=true`，`data` 里是**原来那笔订单**（orderId 相同），库存与事件都不再动 |
| 库存失败 | 抛 409/503 → 全局事务回滚 → 占号行一起消失，同一个 `requestNo` 补货/恢复后可重试 |
| 老入口 | `GET /order/placeOrder?userId=…` **删除**（非幂等，与库存侧的处理保持一致）；演示用的 `/placeOrder/commit`、`/placeOrder/rollback` 保留，内部每次生成新号 |

## 3. 流程

```
POST /order/placeOrder {requestNo, userId, commodityCode, count}
  ① 校验参数（requestNo/userId/commodityCode ≤64，count 正整数）
  ② INSERT order_request(request_no) —— 撞 uk_request_no 说明重发
        └─ 撞键 → SELECT … FOR UPDATE 读原行 → 返回原订单（duplicated=true）
  ③ INSERT order_tbl → 拿自增 id
  ④ Feign 扣库存，deductNo = "order-<id>"（库存侧幂等）
  ⑤ UPDATE order_request SET order_id = <id>
  ⑥ 同事务写 outbox 事件 order.created
```

**为什么先占号再落单**：占号行是「这次请求已经被受理」的唯一凭据。反过来（先落单再写号）在并发下会先产生两笔订单，再去重已经晚了。占号行和订单、库存扣减、outbox 在同一个本地事务里，失败一起回滚，不会留下「占了号却没下单」的孤儿。

**撞唯一键之后为什么要 `FOR UPDATE` 再读**：MySQL 默认 REPEATABLE READ，事务的快照在第一次读时定下来；等唯一键冲突返回时，另一笔事务其实已经提交，但当前快照可能还看不到它。锁读是「当前读」，能读到最新提交的那行。

**`order_id` 为空的兜底**：唯一键插入会阻塞到另一个事务提交或回滚——提交了就能读到 `order_id`；回滚了本次插入会成功、直接走正常流程。所以「撞键但读不到行」理论上不会出现，真出现就返回 409「同一请求正在处理」，绝不返回一个没有订单的 200。

## 4. 表结构

```sql
CREATE TABLE IF NOT EXISTS order_request (
  id         BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
  request_no VARCHAR(64) NOT NULL COMMENT '调用方生成的幂等键',
  order_id   INT         NULL COMMENT '受理后回填的订单号；未回填说明还没走完',
  created_at DATETIME    NOT NULL COMMENT '创建时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_request_no (request_no)
) COMMENT '下单请求幂等记录';
```

`order_id` 允许为空：占号与回填之间隔着一次自增插入与一次 Feign 调用。清理策略同 `stock_deduct`（只增不删的话同样会越来越大），留作后续项。

## 5. 接口变化

- 新增 `POST /order/placeOrder`，体 `{requestNo, userId, commodityCode, count}`。
- 响应 `data` 从「库存服务的原始返回值」改成订单视图：
  `{"orderId":1,"userId":"U1","commodityCode":"product-1","count":2,"money":10.00,"duplicated":false}`。
  之前把库存服务的 `data` 原样透传，等于把下游内部结构暴露给下单方；现在下单方看到的是订单。
- 删除 `GET /order/placeOrder`（非幂等，调用会 405）。
- 演示端点 `/placeOrder/commit`、`/placeOrder/rollback`、`/placePoint/commit`、`/placePoint/rollback` 保留，内部用 `demo-<uuid>` 作为 `requestNo`。

## 6. 测试

`OrderRequestIdempotentIntegrationTest`（真实 MySQL + HttpServer 冒充库存服务 + 随机端口）：

- 首次下单：200、`duplicated=false`、订单 1 行、占号行 `order_id` 已回填、桩收到一次 POST 且 `deductNo=order-<id>`；
- 同号重发：200 且 `duplicated=true`、`orderId` 与首次一致、订单仍 1 行、桩**只被打过一次**（库存不重复扣）；
- 并发同号：两个线程同时提交，两笔都 200、订单 1 行、桩命中 1 次；
- 库存 409：503、订单 0 行、占号行 0 行（不烧号），桩恢复后同号重试成功；
- 参数矩阵：`requestNo` 缺失/空白/65 字符、`userId` 空白、`commodityCode` 超长、`count=0` 全部 400，且订单表与占号表都不动；
- 老 `GET /order/placeOrder` 返回 405，不产生订单。

`OrderServiceImplTest`（Mockito）：断言发给库存服务的 `deductNo` 仍是 `order-<订单主键>`，重发分支不调用库存服务、不发事件；`insert` 未回填主键时抛异常。

## 7. 已知取舍

- 不做过期清理：与 `stock_deduct` 一样会一直长，后续可以复用归档范式（`order_request` 按 `created_at` 归档）。
- 不校验「同一 `requestNo` 参数是否一致」：重发时若用户改了商品或数量，返回的仍是第一次的订单——把差异暴露给调用方，比自己比对参数更能发现前端 bug。
- `requestNo` 的生成责任在调用方。仓库内的演示端点每次生成新号，所以它们**不幂等**，只用于手工看 Seata 回滚。
