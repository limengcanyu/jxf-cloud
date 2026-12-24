# 补货没有入口（`POST /stock/inbound`）

## 1. 目标

库存只有「往下走」的入口。账本里 `kind` 定义了 `IN` / `OUT` / `ADJUST` 三种，实际能写进去的只有两种：扣减写 `OUT`，开账那条 SQL 写 `IN`（`ref_no = opening-<商品>`）。也就是说，**补货没有接口**——货到了只能改库，或者等对账把负库存报出来再人工 `UPDATE`。

这带来两个具体的坏处：

- 改库不写账本，账链立刻断一截，下一轮对账开始报「账实不符」，而根因是补货这个动作本身没人记账；
- 「库存不足」这个最常见的运营事件，现在唯一的出路是把商品 `count` 手工调大。没有单据号，事后查不清是谁、什么时候、补了多少。

要的是一个与扣减对称的写入口：带幂等键、走账本、把余额快照记下来。

## 2. 现场

`StockServiceImpl.deduct` 已经是完整的一条链：`claim`（`stock_deduct.uk_deduct_no` 抢键）→ 原子 `UPDATE ... SET count = count - ? WHERE count >= ?` → 读回余额 → 记 `OUT` 账 → 返回 `applied`。扣减有自己的一张幂等表，是因为「这个号扣了多少、有没有记账」是两个问题，而 `stock_deduct` 只回答第一个。

入库不一样：**入库本身就是一笔账**，`stock_ledger.uk_kind_ref(kind, ref_no)` 天然就是幂等键，不需要第二张表。少一张表也少一处「表里有、账本里没有」的中间态。

## 3. 口径

`POST /stock/inbound`，请求体：

```json
{"inboundNo": "po-20261224-001", "commodityCode": "product-1", "count": 30}
```

返回：

```json
{"inboundNo": "po-20261224-001", "commodityCode": "product-1", "count": 30,
 "balanceAfter": 130, "applied": true}
```

| 情况 | 结果 |
| --- | --- |
| 首次 | `count = count + 30`，账本一行 `IN` / `delta=+30` / `balance_after=130` / `ref_no=inbound-po-20261224-001`，`applied=true`，200 |
| 同一个 `inboundNo` 重发，商品与数量都对得上 | `applied=false`，`balanceAfter` 给当前余额，库存不变，200 |
| 同一个 `inboundNo`、换了商品或数量 | 409，库存不变 |
| 商品不存在 | 404，不自动建商品行（补货是给已有商品；建行归商品主数据） |
| 参数缺失 / 数量 ≤0 / 超上限 / 超长 | 400 |
| `inboundNo` 或 `commodityCode` 是 `opening-…` | 400（见 §4） |

校验口径与扣减一致：`inboundNo`、`commodityCode` 去空白后非空、≤64；`count` 是 1..1 000 000。**共用一个上限常量**：一个是「一次最多补多少」，一个是「一次最多扣多少」，数字一样但含义不同，各自留常量、不互相引用。

## 4. 为什么 `ref_no` 要加前缀

开账写的是 `ref_no = opening-<商品>`，而 `uk_kind_ref` 对 `(kind, ref_no)` 唯一。如果入库直接把调用方的 `inboundNo` 当 `ref_no`，谁传一个 `opening-product-1` 就能「第二次开账」——那不是补货，是伪造期初。所以入库统一写 `ref_no = inbound-<inboundNo>`，与开账的前缀同族、互不重叠。

调用方自己带 `opening-` 前缀的直接拒掉（400）：留着它只会在账本里造出一行看起来像开账、实际是补货的记录。`inbound-` 开头的不拦——重发时它就是个普通号，前缀会被再加一层，账本里只会有一行（`uk_kind_ref` 管住）。

## 5. 为什么不能照抄扣减的「先抢键再改数」

扣减能先 `claim` 是因为 `stock_deduct` 只记「扣多少」，不需要知道扣完剩多少。入库的幂等键在账本上，而账本行的 `balance_after` **必须**在 `UPDATE` 之后才读得到，所以只能是「先改数、再记账」。

于是顺序变成：

1. **快路径（不写库）**：按 `(IN, inbound-<no>)` 读账本。有就拿 `delta` 与商品比对 → 重放或 409；
2. **写路径（一个事务）**：`UPDATE stock_tbl SET count = count + ?`（0 行 → 404）→ 读回余额 → 插账本行；
3. **撞唯一键**（并发同号，两个请求都过了第 1 步）：事务整体回滚（余额一起回滚，不会多加），回到第 1 步再判一次。

第 3 步有个实现上的硬要求：**写路径必须在另一个 bean 上**。两件事同时成立才行——

- 在同一个 `@Transactional` 方法里 `catch` 掉 `DuplicateKeyException`，事务已被标记 rollback-only，方法正常返回也会在提交时炸；
- 拆成私有方法没用：自调用不过代理，`@Transactional` 不生效，`UPDATE` 会在没有事务的情况下先落盘，撞键后余额回不去。

所以结构是 `StockInboundService`（公开、无事务：校验 → 快路径 → 调写路径 → 撞键回落快路径）+ `StockInboundWriter`（`@Transactional`，只做三步写）。

## 6. 边界

- **不做入库单表**：账本就是单据，`ref_no` 就是单号；再加一张表只会多一处对不上的地方；
- **不做批量**、不做红冲（红冲是 `ADJUST`，留给人，理由同 `stock-ledger.md`）；
- **不复用扣减的拒绝原因指标**：那族标签是扣减的闭集，往里塞入库原因会让既有看板口径变脏；入库这条链路只打日志；
- **不自动建商品行**：补货针对已有商品，商品主数据不归库存服务；
- **不加锁、不做预占**：`count = count + ?` 本身就是原子的，行锁足够。

## 7. 谁读谁写

- 写：运营 / 采购补货时调一次，带自己的单号；
- 读：`GET /stock/balance` 会立刻看到新余额；对账的账实、账链两条从此把入库算进链里。

## 8. 看得见吗

补货成功后 `GET /stock/balance?commodityCode=product-1` 的 `count` 与 `ledgerBalance` 一起变大、`consistent=true`，`lastLedgerId` 指向刚写的这一笔。这是验收时最直接的一条：一个动作，两个读口同时认。

## 9. 测试与验收

`StockInboundHttpTest`（真 MySQL + 真 Tomcat，表用 `docs/sql/stock.sql` 建）：

1. 补 30 → 200，`applied=true`、`balanceAfter=130`，`stock_tbl.count=130`，账本恰好一行 `IN` / `+30` / `130` / `ref_no=inbound-…`；
2. 同一号重发 → 200，`applied=false`，余额仍 130，账本仍一行；
3. 同一号换数量 → 409，余额仍 130；
4. 同一号换商品 → 409；
5. 商品不存在 → 404，账本没有这行；
6. `count=0` / `count=-1` / 超过上限 / `inboundNo` 为空 → 400，余额不变；
7. `inboundNo=opening-product-1` → 400；
8. 补 30 再扣 3：账链两笔相邻差分别等于各自 `delta`（130 → 127），证明 `balance_after` 没写错。

反向变异两条：

- 把 `ref_no` 的前缀去掉 → 第 7 条必须红；
- 写路径挪回同一个类（自调用）→ 第 2 条在并发下不再保证只加一次——这条没法稳定复现并发，改为**静态**判据：`StockInboundWriter` 上必须有 `@Transactional`，且 `StockInboundService` 不标（用一个测试断言注解存在，防止后来的人图省事合并回去）。

验收：`./scripts/verify.sh -m athena-stock-service` 全绿（stock 119 → 127）。

## 10. 不做的事

- 不做入库单、不做批量、不做导入、不做审批流；
- 不做红冲 / 冲销（`ADJUST` 是人工动作，不走接口）；
- 不加指标与告警、不加配置开关、不落第二张状态表；
- 不顺手改扣减：两条链形状不同（一条先抢键、一条先改数），合并成一个抽象会把「为什么不一样」藏起来。