# 一个商品现在还有多少

## 1. 目标

库存服务对外只有两个入口：扣减（`POST /stock/deduct`）和批量查扣减结果（`POST /stock/deduct/query`）。
**没有一个「查这个商品现在还剩多少」的读口**——客服问「客户说没扣成功，到底还有多少」，后台要看某个商品余量，
只能连库 `select * from stock_tbl`，或者跑一遍全量对账（它只报不一致的商品，不报正常商品的数）。

这件补一个单商品读数：现货与账本一起给，并顺手告诉调用方这两个数是否一致。

## 2. 现场

对账有五种检查（见 `stock-ledger.md` §5），第一条「账实不符」就是 `stock_tbl.count <> 账本最新 balance_after`：

```sql
SELECT s.commodity_code, s.count AS balance, l.balance_after AS ledger_balance
FROM stock_tbl s
JOIN (… ROW_NUMBER() OVER (PARTITION BY commodity_code ORDER BY id DESC) …) l
  ON l.commodity_code = s.commodity_code
WHERE s.count <> l.balance_after
```

这套口径是对的，但它**只输出不一致的行**：商品正常时什么都不说。而人最常问的恰恰是「这个商品现在多少」。

## 3. 口径

```
GET /stock/balance?commodityCode=P001
```

```json
{
  "code": 200,
  "message": "ok",
  "data": {
    "commodityCode": "P001",
    "count": 37,
    "ledgerBalance": 37,
    "consistent": true,
    "lastLedgerId": 1204,
    "lastChangedAt": "2026-12-24T14:31:07"
  }
}
```

- `count` 取 `stock_tbl.count`（现货）；`ledgerBalance` 取该商品**账本最新一笔的 `balance_after`**，不是 `SUM(delta)`——
  与对账第一条同一口径，账链断了的时候两个数会不一样，那时候要暴露差异而不是用求和抹平。
- 没有账本记录（只有开账前的老数据）：`ledgerBalance` 为 `null`、`consistent=false`、`lastLedgerId` 与 `lastChangedAt` 也为 `null`。
- `consistent` 只是把对账第一条的判据按商品算一遍，**不是第六种检查**，也不改变对账行为。
- 商品不存在：404（与扣减的 `404 商品不存在` 一致），不返回 `count=0`——「没有这个商品」和「有但为零」是两件事。

## 4. 为什么不做成对账端点的一个参数

对账端点是「扫一遍、给结论」，它的成本与商品数成正比，还带限速与轮次缓存；单商品读数是「查一行、立刻答」，
两者混在一起会让对账端点多一条完全不同的语义（`?commodityCode=` 时退化成单查），调用方也分不清拿到的是
「本轮对账结论」还是「现在这一刻的数」。分开：`GET /stock/reconciler` 给结论，`GET /stock/balance` 给当下。

## 5. 边界

- **只读**：不写审计、不动账本、不加锁；并发扣减时读到的是某一刻的快照（`count` 与 `ledgerBalance` 两条查询之间
  可能夹进一笔扣减，此时 `consistent=false` 是真实的瞬时状态，不是 bug——这一点写进方法的 Javadoc）。
- **不做批量**：订单侧一次要 200 个号，走已有的 `/stock/deduct/query`；这里一次一个商品，URL 里带编码即可。
- **不加缓存、不加指标、不加告警**：查得慢是索引的事（`stock_tbl` 有 `commodity_code` 唯一键，账本有
  `(commodity_code, id)` 走主键序），不是缓存的事。
- **不改网关**：`/stock/**` 已路由，路径在既有前缀下。

## 6. 谁读谁写

| 位置 | 变化 |
| --- | --- |
| `services/athena-stock-service` | 新增 `dto/StockBalanceView`、`StockService.balance(String)` + 实现、`StockController` 加 `GET /balance`、`StockLedgerMapper` 加一条「取最新一笔」的查询 |
| 测试 | `StockBalanceHttpTest`（真实 MySQL，3 条：一致 / 无账本 / 商品不存在 404），沿用现有 IT 的建表与 `@SpringBootTest` 形态 |

## 7. 看得见吗

`GET /stock/balance?commodityCode=P001` 直接可见；`consistent=false` 时日志打一条 WARN（带商品与两个数），
**不打 ERROR、不触发告警**——单商品瞬时不一致在并发扣减下是正常现象，对账那套才有权判定「真的不一致」。

## 8. 测试与验收

`StockBalanceHttpTest`（真实 MySQL）：

1. 开账 100、扣 3 → `count=97`、`ledgerBalance=97`、`consistent=true`、`lastLedgerId` 是那笔扣减的 id；
2. 只有 `stock_tbl` 行、账本一条都没有（模拟开账前的存量数据）→ `ledgerBalance=null`、`consistent=false`，HTTP 仍是 200；
3. 商品不存在 → 404，`message` 里带商品编码。

反向变异：把 `consistent` 判据写成 `count != null`（永远 true），第 2 条必须红；把 404 改成返回 0，第 3 条必须红。

验收：`./scripts/verify.sh -m athena-stock-service` 通过（新增 3 条，stock 110 → 113）；`GET /stock/balance`
用真实起一次服务或 IT 里验 JSON 字段名与 `Result` 形态；文档数字不改（不涉及告警/端点计数——
这是业务端点，不在 `runbook` 的「自定义端点」统计里）。

## 9. 不做的事

- 不做批量查、不做分页、不做「按库存区间筛选」；
- 不加缓存、不加指标、不加告警、不写审计表；
- 不返回账本明细（要看流水走对账或直接查库）；
- 不在这个端点上做扣减预占/冻结（预占是另一件事，需要表结构与状态机，不塞进读口）。

## 10. 开发记录

### 10.1 落地的类

- `dto/StockBalanceView`：record，六个字段与第 3 节 JSON 一一对应，没加 `@JsonInclude`——
  `ledgerBalance`、`lastLedgerId`、`lastChangedAt` 缺值时显式给 `null`，比「字段消失」好排查。
- `StockService.balance(String)` + `StockServiceImpl.balance`：校验 → 查现货 → 查账本最新一笔 → 组视图。
- `StockController#balance`：`GET /stock/balance`，`commodityCode` 声明 `required = false`，
  缺参交给 service 抛 400，保证错误体始终是 `Result`（与扣减端点同一处理方式）。
- `StockBalanceHttpTest`：3 条真实 MySQL + 真实 Tomcat 的 IT。

### 10.2 与设计的偏差

1. **账本「最新一笔」没进 Mapper**：用 `QueryWrapper.eq("commodity_code").orderByDesc("id").last("LIMIT 1")`，
   没给 `StockLedgerMapper` 加自定义方法。理由：只有这一处用，加接口方法会让 Mapper 多一个
   「业务味」的方法；`id` 是自增主键，`ORDER BY id DESC LIMIT 1` 走主键回扫，量级完全够。
2. **404 直接 `new ApiException(...)`，不走 `reject(...)`**：`reject` 会记
   `StockDeductRejectionMetrics`，而「客服查一个不存在的商品」不是扣减被拒，混进去会让拒因看板
   失真（第 5 节说「不加指标」，这里连既有指标也不蹭）。
3. **`consistent` 用 `Integer.intValue()` 比较**：`ledgerBalance` 是 `Integer`，
   直接 `== count` 会拆箱比较值没错，但和 `null` 判断混在一起容易看错；显式拆箱更直白。

### 10.3 变异验证（真跑，不是嘴上说）

- **变异 A**：`boolean consistent = true;` → `StockBalanceHttpTest` 3 条里
  `noLedgerStillAnswers` 红（24.10 s，BUILD FAILURE）。
- **变异 B**：`count == null` 时改成 `count = 0` 继续走 → `unknownCommodityIsNotFound` 与
  `noLedgerStillAnswers` 两条红（22.55 s，BUILD FAILURE）。
- 两个变异都单独用 `-Dtest='StockBalanceHttpTest'` 跑，改完立刻还原（`/tmp/an36_impl.good`）。

### 10.4 验收数字

- `mvn -o -pl :athena-stock-service test`：**113 条全绿**（110 → 113，正好 3 条），
  `StockBalanceHttpTest` 3 条 11.35 s。
- 模块级 checkstyle 0 violation、spotless 55 个文件 clean——新增文件没破坏既有格式基线。
- 跑完清容器：只删 `label=org.testcontainers=true` 且 `status=exited` 的，再 `docker volume prune -f`。

### 10.5 踩坑

- IT 里 `HttpClient` GET 的 URL 参数要 `URLEncoder.encode`：商品编码将来可能带空格/中文，
  直接拼串在真实 Tomcat 上会 400，测试里先按 URL 语义写对。
- 断言 `lastLedgerId` 时用 `data.getLong(...).longValue()` 与 `MAX(id)` 比：fastjson2 的
  `getLong` 返回 `Long`，record 的 `id` 是 `long`，两边都拆箱再比，避免 `Long` 用 `==` 比引用。
