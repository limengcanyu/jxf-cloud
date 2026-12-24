# 归档不删对账刚指认的那一行

## 1. 目标

库存对账的「账链断裂」会指出具体一行 `stock_ledger.id`，而账本归档只保证每个商品留**末笔**，
窗口外的中间行一律删。这两件事撞在一起就是：**告警刚把证据指给你，归档第二天把它删了**。
这一件让归档绕开最近一次成功对账点名过的行。

## 2. 现场

`StockLedgerArchiver` 的 SQL 是「`created_at < cutoff` 且不在每个商品的 `MAX(id)` 里」就删，
分批 `LIMIT`。它不关心这些行有没有被别的东西引用——正常情况也不需要关心，账本行是只读事实。

但账链断裂的判定是「本笔 `balance_after` ≠ 上一笔 `balance_after` + 本笔 `delta`」，它指向的恰恰是
**窗口外的老行**（新行刚写，不可能超 180 天）。于是：

1. 第 N 天对账报「`commodityCode=p1, id=41` 断了」；
2. 同一晚归档跑一轮，`id=41` 早于 cutoff、又不是末笔 → 删掉；
3. 第 N+1 天有人 `curl` 端点，`brokenLinks` 空了，链条看起来接上了。

**不是修好了，是证据没了。** 上一件（`stock-reconciler-last-round.md`）用缓存把结论留了下来，
但缓存里也只是一串 id，行没了照样查不下去。

## 3. 保护什么

| 取什么 | 不取什么 |
| --- | --- |
| **最近一个成功轮**的 `brokenLinks[].id` | 全部 8 轮的并集——更早的轮次已经被更新的轮次覆盖，留着只会让保护集合越来越大 |
| 只有 `brokenLinks` | `balanceMismatches`（按 `commodityCode`，不指向行）、`deductsWithoutLedger`（指向 `stock_deduct`，那张表有自己的归档）、`missingLedger`（本来就没有行） |

「最近一个**成功**轮」而不是「最近一轮」：最近一轮可能是失败轮（`report=null`）。这时若按「最近一轮」取，
保护集合会瞬间清空，而**失败轮恰恰是最可能紧接着跑归档的时候**（同一个库、同一个维护窗口）。
所以沿 `rounds.snapshot()` 从新往旧找第一条 `success=true` 的。

上限天然存在：`brokenLinks` 被 `athena.stock.reconcile.max-mismatch` 截断（默认 20），
所以 SQL 里最多拼 20 个占位符，不会出现「IN 列表几千个」那种事。

## 4. 怎么保护

在既有删除语句的 `WHERE` 里追加一段（集合为空时不拼）：

```sql
DELETE FROM stock_ledger
 WHERE created_at < ?
   AND id NOT IN (SELECT keep_id FROM (
         SELECT MAX(id) AS keep_id FROM stock_ledger GROUP BY commodity_code
       ) t)
   AND id NOT IN (?, ?, …)          -- 最近一次成功对账点名的行
 LIMIT 500
```

参数顺序不变（`cutoff` 在前），只在后面追加 id。为什么不在内存里「先查候选、过滤、再按 id 删」：
那要两次往返、还要处理候选被并发删掉的情况；一条语句让 MySQL 自己决定，代价最小。

## 5. 会不会把归档堵死

被保护的行仍满足 `created_at < cutoff`，所以**每一轮都会再次出现在候选里**。分两种情况：

- 保护集合 ≤ 20、批次默认 500：一轮里被保护的行只占一小撮，删除数照样能到 500，正常推进。
- 极端情况：某商品窗口外的行**全部**被点名（`batchSize` 很小、或 `max-mismatch` 配得极大）。
  这时某一批可能删出 0 行，`deleted < batchSize` 触发提前结束——本轮少删，下一轮还会再来。

已知边界、不额外处理：为此加「跳过保护行继续往后扫」的游标逻辑，复杂度远超收益；而 `batchSize` 默认 500、
`max-mismatch` 默认 20，两者差一个数量级，正常配置撞不上。文档写清，不在代码里加跨模块的
「`batchSize` 必须大于 `max-mismatch`」校验——那是两个互不知道对方的配置。

**被保护的行不会永久留下去**：一旦某轮对账不再报它（有人修好了，或它已经不在断链里），
下一轮归档就会把它删掉——保护是「跟着结论走」，不是「永久钉住」。

## 6. 谁读谁写

- 归档任务每轮开始时读**一次** `rounds.snapshot()`，算出保护集合，整轮用它；轮中不再重读（一轮几秒，
  对账不会插进来）。
- 归档不写缓存，也不改变对账的任何语义——它只是「路过时让一让」。
- 失败轮不清空保护（见第 3 节），这是这一件唯一需要小心的地方。

## 7. 看得见吗

不加新 Counter。理由：同一行可能被保护 8 天，每天 +1，累计值没有含义；而「本轮保护了几行」是**瞬时**信息，
该出现在端点和日志里：

- `POST /actuator/stock-ledger-archive` 的 `TriggerResult` 加一个 `protected`（本轮保护集合大小）；
- 每轮一行 `INFO`：`库存账本归档完成：cutoff=…, deleted=…, protected=3`。

现有 `athena.stock.ledger.archive{result=deleted|failed}` 一个字节都不动——「删了多少」仍然是它。

## 8. 测试与验收

`StockLedgerArchiveTest`（真实 MySQL，11 例 → 14 例）补三例：

1. **窗口外的断链行被保护**：造五行账（每行窗口外），把中间那行写进一条成功轮缓存，跑归档 →
   该行还在、其它窗口外非末笔行被删；`protected=1`。
2. **失败轮不清空保护**：先记一条成功轮（点名 `id=41`），再记一条失败轮，跑归档 → `id=41` 仍在。
   这条钉的是「最近一个成功轮」而不是「最近一轮」。
3. **没有缓存时行为不变**：不写任何轮次，跑归档 → 窗口外非末笔行照删（既有语义回归）。

既有 11 例里凡构造 `StockLedgerArchiver` 的地方补参数（空 `StockReconcileRounds` 即可，行为与今天一致）。

变异（必须实测）：
① 保护集合取 `latest()` 而不是「最近一个成功轮」→ 第 2 条红；
② 拼 SQL 时漏掉 `AND id NOT IN (?)` → 第 1 条红；
③ 空集合时也拼 `NOT IN ()` → 既有 11 例全红（SQL 语法错）。

`GET /actuator/stock-ledger-archive` 的快照**不加** `protected`（那是「上一轮的读数」，而快照里的
`lastDeleted` 是删除数；混在一起要再定义一次「protected 是上一轮还是本次」，不值）。只有写操作回。

## 9. 不做的事

- 不落表记「哪些行要保护」：缓存已经是进程内存、重启即空，落表就要清理，而这份数据生命周期只有几天；
- 不保护 `deductNo`（`stock_deduct` 有独立归档，且删了不影响账本链条的判定）；
- 不做「归档前导出被删行」：与 [账本保留与归档](stock-ledger-retention.md) 的结论一致——需要审计就调窗口，不做第二份存储；
- 不改 180 天窗口、不改分批策略、不加 `batchSize` 与 `max-mismatch` 的联动校验（见第 5 节）；
- 不动幂等表归档（`StockDeductArchiver`）与订单侧。

## 10. 开发记录

落地：`StockLedgerArchiver` 多一个依赖 `StockReconcileRounds` 与一个 `lastProtected` 计数，`archiveOnce`
每轮开头读一次保护集合，`DELETE_SQL` 的 `WHERE` 里多一个 `%s` 片段（空集合时是空串），`guard()` 负责拼
`AND id NOT IN (?, ?, …)`、`args()` 保证 `cutoff` 在前、id 在后；`StockLedgerArchiveScheduler` 暴露
`lastProtected()` 直通；`StockLedgerArchiveEndpoint.TriggerResult` 多一个字段；`StockLedgerArchiveConfiguration`
的 `stockLedgerArchiver(...)` 多注入 `StockReconcileRounds`（该 bean 由对账装配提供，**不受 `ledger-archive.enabled`
影响**，也不需要 `reconcile.enabled=true`——缓存空就按空集合走，行为与改造前一致）。

与设计的三处偏差：

1. **既有 11 例一行没改**。设计说「凡构造 `StockLedgerArchiver` 的地方补参数」，实际做法是保留全部旧重载
   （4 参、带表名的 5 参）并让它们内部退化成空 `StockReconcileRounds`：测试构造不必改，语义也不变。
   现在一共四个重载：4 参、4 参 + rounds、5 参带表名、6 参全量。
2. **端点字段叫 `protectedRows` 而不是 `protected`**。`protected` 是 Java 关键字，record 的组件名不能用它；
   JSON 里读到的就是 `protectedRows`，含义仍是本轮保护集合大小。
3. **变异 ②（漏掉 `AND id NOT IN (?)`）报的是 ERROR 而不是断言失败**——SQL 只剩一个占位符而传了两个参数，
   驱动先抛参数不匹配。结论一样：两条保护用例都会红。

坑一条：第一次整类跑 14 例全红，报 `Communications link failure`，`docker ps` 里却有别的容器在跑
（一台机器上还有 k6 压测容器占着内存），同一份代码过几分钟重跑即全绿——**整类 `ExceptionInInitializerError`
先看是不是容器没起来，别急着改代码**。另加一条老坑：用编辑工具整文件写 Java 会吃掉末尾换行，checkstyle
`NewlineAtEndOfFile` 当场红。

测试：`StockLedgerArchiveTest` 11 → 14 例（保护断点行 / 失败轮不清空保护 / 无缓存行为不变），stock 模块
105 → 108 条全绿。三条变异实测有效：① 保护集合取 `latest()` → `failureRoundDoesNotClearProtection` 红；
② SQL 漏掉保护片段 → 两条保护用例红；③ 空集合也拼 `NOT IN ()` → 9 例红（SQL 语法错）。

