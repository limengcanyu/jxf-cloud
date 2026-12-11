# 库存扣减：并发安全、参数校验与幂等键（stock-service）

## 1. 问题

原来的 `StockServiceImpl.deduct` 是典型的「读—改—写」：

```java
Stock stock = stockMapper.selectOne(wrapper);
stock.setCount(stock.getCount() - count);
stockMapper.updateById(stock);
```

在事务里也挡不住并发：两个请求都读到 `10`，各自算出 `4`，先后写回，结果两笔都「成功」但只扣了一次——**超卖**。顺带三个问题：

- `count` 没有任何校验：传 `-5` 等于加库存，传 `null` 拆箱 NPE。
- 商品不存在时 `selectOne` 返回 `null`，`stock.getCount()` 直接 NPE，客户端看到 500。
- 扣到负数没人拦：余额检查在应用层，写库没有任何兜底。

并发问题修完之后还剩一个：**重发会重复扣**。下单链路里 Feign 超时、上游重试、Seata 分支重放都可能把同一个业务动作发两次，而扣库存不是幂等的。

## 2. 改法

**① 一条带条件的 UPDATE。**

```sql
UPDATE stock_tbl SET count = count - #{count}
WHERE commodity_code = #{commodityCode} AND count >= #{count}
```

「够不够」和「扣」在同一个语句里完成，由数据库行锁串行化。影响行数 `1` 即成功，`0` 说明条件不满足——此时再查一次当前库存，用来区分是「商品不存在」（404）还是「库存不足」（409）。

再查一次不是为了判断能不能扣（那会退回到读改写），只是为了给调用方一个准确的错误码；这中间被别的请求改掉也没关系，错误码本来就是瞬时快照。

**② 参数校验在 service 层。** `commodityCode` 非空、最长 64；`count` 必须是正整数（`null`、`0`、负数都 400）。接口签名从 `int count` 改成 `Integer count`，否则 controller 少传参数时在拆箱处就 NPE 了，校验根本轮不到执行。

**③ 数据库兜底。** `docs/sql/stock.sql` 的建表语句加了 `CHECK (count >= 0)`。应用层写错、手工改库、以后有人加一条绕过 service 的 SQL，都写不进负数。老库（`docs/Seata/db.sql` 建的）没有这条约束，需要手工 `ALTER TABLE` 补，这是已知差距。

**④ 保留 Seata 演示分支。** `product-2` 仍然在中途抛 `RuntimeException`，用来观察分布式事务的撤销；它排在参数校验之后，所以只有参数合法时才会命中。

**⑤ 幂等键。** 新增 `POST /stock/deduct`，请求体 `{deductNo, commodityCode, count}`，`deductNo` 由调用方生成（订单号、出库单号），必填、最长 64。

扣减前先往 `stock_deduct` 插一行，`uk_deduct_no` 是唯一键：

- 插入成功 → 继续走条件 UPDATE；响应 `applied=true`，带扣减后的 `remaining`。
- 撞唯一键（`DuplicateKeyException`）→ 这次请求之前已经扣过，把原记录查出来原样返回，`applied=false`，**库存一点都不动**。

为什么是「插唯一键」而不是「先查有没有、没有再插」：后者在并发下两个请求会同时查到「没有」，然后都去扣。唯一键把「判断有没有」交给数据库，这是原子操作。

**事务边界很关键**：幂等记录和库存扣减在同一个事务里。库存不足抛 409 时事务回滚，那条幂等记录一起消失——库存不足不是「已经扣过」，补货之后同一个 `deductNo` 必须还能重试。如果记录留下来了，这个 `deductNo` 就被永久烧掉，调用方只能换号，账就对不上了。

扣减只有 POST 一个入口（见第 8 节）；`GET /stock/deduct` 的老路径已经删掉了。

## 3. 错误码

| 情况 | HTTP | 响应体 |
| --- | --- | --- |
| 成功（首次） | 200 | `{"code":"0","data":{"deductNo":"…","applied":true,"remaining":97,…}}` |
| 成功（同号重发） | 200 | `applied=false`，`remaining` 是当前库存，库存未改动 |
| `deductNo` 空/空白/超长、`commodityCode` 空/超长、`count` 缺/0/负 | 400 | `Result`，`code` 为 `"400"` |
| 请求体缺失 | 400 | `Result`，`code` 为 `"400"`（controller 的 `@RequestBody(required=false)` 兜住） |
| 商品不存在 | 404 | `Result`，`code` 为 `"404"` |
| 库存不足 | 409 | `Result`，`code` 为 `"409"`，`message` 带当前库存；幂等记录随事务回滚 |
| 用 `GET` 调 `/stock/deduct` | 405 | 老路径已删除，请求进不到业务方法 |

## 4. 表结构

```sql
CREATE TABLE IF NOT EXISTS stock_deduct (
  id             BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  deduct_no      VARCHAR(64)  NOT NULL COMMENT '调用方生成的幂等键',
  commodity_code VARCHAR(255) NOT NULL COMMENT '商品编码',
  count          INT          NOT NULL COMMENT '本次扣减数量',
  created_at     DATETIME     NOT NULL COMMENT '创建时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_deduct_no (deduct_no),
  KEY idx_commodity_created (commodity_code, created_at)
) COMMENT '库存扣减幂等记录';
```

`idx_commodity_created` 现在没被查询用到，是为了以后按商品+时间排查「这个商品的扣减都被谁重放过」，顺手加上比事后补索引便宜。

## 5. 测试

`StockDeductIntegrationTest`（13 例，真实 MySQL + 真实 Tomcat）：

- 正常扣减、恰好扣光；
- 库存不足 409 且**一行都不改**；商品不存在 404；
- 参数矩阵（缺参、`null`、`0`、负数、空白、超长）全部 400，且库存不动；
- **并发**：库存 10、两个线程各扣 6 同时发起，只有一个成功、另一个 409，最终库存 4；
- 绕过应用直接 `UPDATE ... SET count = -1` 被数据库 CHECK 拒绝；
- HTTP 层：成功返回 `data.applied=true`，400/404/409 三档状态码；
- **幂等**：同一个 `deductNo` 发两次，第一次 `applied=true` / `remaining=97`，第二次 `applied=false` / 库存仍是 97，`stock_deduct` 只有一行；
- **并发同号**：两个线程同时提交同一个 `deductNo` 各扣 30，结果恰好一个 `applied`、一个幂等命中，库存 70；
- **409 不烧号**：库存 2 时扣 5 拿 409，`stock_deduct` 零行；补到 10 后同一个 `deductNo` 重试成功，库存 5；
- **deductNo 校验**：`null`、空白、65 字符都 400，库存不动；
- **GET 已删除**：`GET /stock/deduct` 拿 405，库存与 `stock_deduct` 都不动——这条用例钉住「没有不带幂等键的入口」，谁把 GET 加回来就变红。

两条有效性的实测都做过：

- 并发安全：把实现临时换回「读—改—写」，报 `[ok, ok] expected: <1> but was: <2>`——两笔都声称扣成功，正是超卖的样子。
- 幂等：把 `claim` 撞键分支临时改成 `return true`（等于关掉幂等），报 `第二次应该是幂等命中 ==> expected: <false> but was: <true>` 与 `[applied, applied] expected: <1> but was: <2>`。

## 6. 已知取舍

- 不做预占/冻结库存。下单链路目前是「下单 → 扣库存 → 扣积分」，失败靠 Seata 回滚；预占需要额外的状态机与超时释放，属于另一个设计。
- `deductNo` 不设过期清理。表会一直长，目前靠 `idx_commodity_created` 支持按时间归档；一天几万单的量级下这张表一年也就千万行内，等真有压力再按 `created_at` 分区或定期删。
- 幂等只保证「同一 `deductNo` 只扣一次」，不校验「同一 `deductNo` 的参数是否一致」。重发时如果数量被改过，返回的是**第一次**的数量——调用方拿到的 `count` 字段就是真相，比自己比对参数更能暴露上游 bug。
- 商品不存在返回 404 而不是 409：调用方拿到 404 基本能判断是配置/编码错了，而 409 表示「现在不行，稍后再试」，语义不同。

## 7. 验收

```bash
./scripts/verify.sh -m athena-stock-service

# 手工验：首次扣减 + 同号重发
curl -s -X POST localhost:8031/stock/deduct -H 'Content-Type: application/json' \
  -d '{"deductNo":"D-1","commodityCode":"product-1","count":3}'    # applied=true
curl -s -X POST localhost:8031/stock/deduct -H 'Content-Type: application/json' \
  -d '{"deductNo":"D-1","commodityCode":"product-1","count":3}'    # applied=false，库存不变

# 库存不足
curl -s -X POST localhost:8031/stock/deduct -H 'Content-Type: application/json' \
  -d '{"deductNo":"D-2","commodityCode":"product-1","count":99999}'    # 409

# 老 GET 路径已删除
curl -s -o /dev/null -w '%{http_code}\n' 'localhost:8031/stock/deduct?commodityCode=product-1&count=3'   # 405
```

## 8. 删除 `GET /stock/deduct`

**为什么删**：这个接口把「改状态」放在 GET 上，本身就不幂等——浏览器预取、代理重放、客户端超时重试都会把一批货扣两次，而且扣完账面上看不出异常。它早期的唯一调用方是 order-service 的 `StockFeignClient`，后者已经切到 `POST` + `deductNo`（见[下单链路接入库存幂等键](order-stock-deduct.md)），删之前确认过仓库内再无调用方（`grep -rn "stock/deduct"` 只剩订单服务的 POST 与 stub）。

**删了什么**：

- `StockController.deduct(String, Integer)` 与 `@GetMapping` 导入；
- `StockService` 的两个重载收成一个 `deduct(StockDeductRequest)`，`StockServiceImpl` 里 `apply(..., deductNo)` 的私有方法随之折叠进主方法，`deductNo` 不再允许为 `null`；
- 测试里所有走 GET 的调用改走 POST，`statusOf`/`deductQuietly` 这两个 helper 补上幂等键；原「GET 不幂等」用例换成「GET 拿 405」。

**保留的兼容痕迹**：只剩文档与 405 这一条用例。若集群里还有老客户端（比如仓库外的脚本）在调 GET，它会拿到 405——这是有意的：静默接受一条不幂等的扣减比报错危险得多。
