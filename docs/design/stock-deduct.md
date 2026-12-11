# 库存扣减：并发安全与参数校验（stock-service）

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

## 3. 错误码

| 情况 | HTTP | 响应体 |
| --- | --- | --- |
| 成功 | 200 | `{"code":"0","data":true}` |
| `commodityCode` 空/超长、`count` 缺/0/负 | 400 | `Result`，`code` 为 `"400"` |
| 商品不存在 | 404 | `Result`，`code` 为 `"404"` |
| 库存不足 | 409 | `Result`，`code` 为 `"409"`，`message` 带当前库存 |

`GET /stock/deduct` 用 GET 是历史契约（order-service 的 Feign 客户端就这么调的）。它不是幂等操作，规范上应该是 POST，但改方法要同时改两个服务与它们的联调用例，留作已知问题。

## 4. 测试

`StockDeductIntegrationTest`（8 例，真实 MySQL + 真实 Tomcat）：

- 正常扣减、恰好扣光；
- 库存不足 409 且**一行都不改**；商品不存在 404；
- 参数矩阵（缺参、`null`、`0`、负数、空白、超长）全部 400，且库存不动；
- **并发**：库存 10、两个线程各扣 6 同时发起，只有一个成功、另一个 409，最终库存 4；
- 绕过应用直接 `UPDATE ... SET count = -1` 被数据库 CHECK 拒绝；
- HTTP 层：成功返回 `data=true`，400/404/409 三档状态码。

并发那条用例的有效性实测过：把实现临时换回「读—改—写」，用例立刻报 `[ok, ok] expected: <1> but was: <2>`——两笔都声称扣成功，正是超卖的样子。

## 5. 已知取舍

- 不做预占/冻结库存。下单链路目前是「下单 → 扣库存 → 扣积分」，失败靠 Seata 回滚；预占需要额外的状态机与超时释放，属于另一个设计。
- 不返回剩余库存。现有契约只回 `data=true`，order-service 也不看这个值；要加得两个服务一起改。
- 商品不存在返回 404 而不是 409：调用方拿到 404 基本能判断是配置/编码错了，而 409 表示「现在不行，稍后再试」，语义不同。

## 6. 验收

```bash
./scripts/verify.sh -m athena-stock-service

# 手工验
curl -s 'localhost:8031/stock/deduct?commodityCode=product-1&count=3'
curl -s -o /dev/null -w '%{http_code}\n' 'localhost:8031/stock/deduct?commodityCode=product-1&count=99999'   # 409
```