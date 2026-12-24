# 库存对账失败要能自己说话

## 1. 目标

库存对账 24h 跑一轮，成功时说话（`last.mismatch` 与端点），**失败时几乎是哑的**：只有一行 ERROR 日志。
这一件给它一个能被 Prometheus 看见的信号，并配一条告警。

## 2. 现在缺什么

三件事，缺一件这条告警都不是「锦上添花」：

| 现象 | 后果 |
| --- | --- |
| 失败只写日志 | 24h 一轮、日志按天滚，人第二天来翻时那一行多半没了；缓存里的 `success=false` 要**主动 curl** 才看得见，告警系统看不到 |
| `athena.stock.reconcile.last.mismatch` 在失败轮不更新 | Gauge 冻在上一轮：那一轮是 0 → 看起来「一切正常」；那一轮 >0 → `AthenaStockReconcileMismatch` 继续响，但没人知道这是几小时前的数 |
| 库里连不上时四条 SQL 全失败 | 服务本身探针会红，但如果只是 `stock_ledger` 表没建（上线漏跑 `docs/sql/stock.sql`），探针不红、对账永远失败、**永远 0 条不一致** |

第三行是最坏的一种：**它长得和「账都平」一模一样**。

## 3. 指标形状

与订单侧同名同义，只是把 `order` 换成 `stock`：

```
athena.stock.reconcile.failed    Counter，累计失败轮数
```

- **不加标签**。失败原因可能是 `Table 'seata_stock.stock_ledger' doesn't exist`、连接超时、SQL 语法错误——
  拿异常文本当标签等于把 Prometheus 的 series 基数交给报错信息。原因留在缓存（`failureMessage`，截断 200 字符）与日志里。
- 不加 `result=ok|failed` 之类：成功轮已经由 `last.mismatch` 表达，多一个「成功计数」没有人会去看。

## 4. 谁记、什么时候记

| 场景 | 记不记 | 为什么 |
| --- | --- | --- |
| 调度跑一轮失败 | **记一次** | 这是这条指标唯一要表达的事 |
| 调度跑成 | 不记 | 成功由 `last.mismatch` 表达 |
| 被锁跳过 | **不记** | 跳过不是失败，是「这一轮没轮到」。记了会让「调度与端点撞车」看起来像故障 |
| 端点现查失败 | **不记** | 现查是人按的，不是调度轮。值班点一次就点亮一条「对账连续失败」的告警，正是最不需要噪音的时候 |

一处实现：`StockReconcileRunner.runScheduled()` 的 `catch` 里调 `reconciler.recordFailure()`，
与「写一条失败轮到缓存」同一行旁边——**失败留痕的两条腿必须同时迈**，只写缓存则监控看不见，只记指标则人看不见原因。

## 5. 告警

新增到 `deploy/monitoring/prometheus/rules/athena-stock-reconcile.yml`：

```yaml
- alert: AthenaStockReconcileFailed
  expr: increase(athena_stock_reconcile_failed_total[1h]) > 0
  for: 30m
  labels:
    severity: warning
  annotations:
    summary: "库存对账连续失败"
    description: "1 小时内对账失败 {{ $value }} 轮，通常是 stock_ledger/stock_deduct 表没建或库不可用；此时对账没有结论（不是「账都平」），先查表结构与库可用性，再手工跑一轮"
    runbook_url: ".../docs/runbook.md#alert-athenastockreconcilefailed"
```

三个选择：

- **表达式与订单侧一字不差**（`increase(...[1h]) > 0` + `for: 30m`）。值班不该为两个同构的东西记两套阈值；
  以后要调阈值也该两边一起调，而不是变成「订单侧 30 分钟、库存侧 2 小时」这种没人记得住的历史。
- **`for: 30m` 不是等自愈**：24h 一轮，等不到下一轮。这 30 分钟是留给「可能是滚动重启那一分钟」的抖动，
  过了还在就叫人——与 `AthenaStockReconcileMismatch` 的 `for: 10m` 不同，那条的数是结论，这条的是「这一轮没结论」。
- **`severity: warning`**：失败不等于账不平。账不平是 critical，查不动是 warning——但都要有人看。

边界必须写进手册，否则这条告警会撒谎：`increase(...[1h])` 是滑动窗口，**失败一次之后 1 小时它自己会恢复**。
恢复只说明「最近一小时没有新的失败」，不说明「下一轮跑成了」——下一轮在 24h 后。

## 6. 与 Mismatch 告警的关系

**不动 `last.mismatch` 的语义**：失败轮不更新、也不清零。

- 清零 → 库里连不上时「账不平」的告警会自己消失，这是把 critical 静默掉，比不报警更糟。
- 保持 → `AthenaStockReconcileMismatch` 可能一直响，但它响的确实是「最后一次成功的那一轮查到的东西」，
  这正是缓存与端点想保护的现场。

两条同时 FIRING 时的读法（写进 runbook）：

> `Mismatch` 的数是**最后一次成功轮**的；`Failed` 在涨说明**最近没跑成**。先修失败，再判断账是不是真的不平——
> 修好后手工跑一轮（`live=true`），拿到的才是现在的结论。

## 7. 连带改动

- `docs/runbook.md`：新增 `### AthenaStockReconcileFailed` 小节（含义 / 第一眼看 / 处置 / 不要做），
  并回到 `### AthenaStockReconcileMismatch` 补一句「数可能是几小时前那轮的，看看 Failed 有没有在响」。
- `README.md`：库存对账那段补一句失败计数与告警名。
- `TESTING.md`：告警 44 → 45 条；补这一件的用例清单与变异。
- `scripts/check_doc_numbers.py` 会对账告警条数；`verify.sh` 的 `[alertmanager]` 段会校验新告警的 `runbook_url` 与锚点。

## 8. 测试与验收

- `StockReconcilerTest` 补 2 例：调度失败一次 → `failed` 计数 1（`SimpleMeterRegistry` 直接读）；
  被锁跳过 → 计数仍是 0。
- `StockReconcilerControllerTest` 补 1 例：`live=true` 现查失败（`reconcileOnce` 抛异常）→ 异常向上抛，
  且 `failed` 计数仍是 0。这条钉的是「现查不记」，很容易在实现时顺手写进 catch。
- 规则本身：`promtool check config`（本机用 docker 镜像跑）+ `verify.sh` 的 `amtool check-config` 与锚点校验。
- 变异：① 把 `reconciler.recordFailure()` 那一行删掉 → `StockReconcilerTest` 失败计数那条红；
  ② 把它挪进 `runLive()` 的 catch（现查也记）→ 控制器那条红；③ 告警表达式改成 `> 100` → 无用例可红，
  这条靠 `verify.sh` 只能保证语法，故在手册里写清语义，不假装有用例覆盖。

## 9. 不做的事

- 不加 `reason` 标签（见第 3 节），不加「最近成功轮时间戳」Gauge——那是另一件事（要跨重启、要落表）；
- 不因为失败而清零 `last.mismatch`（见第 6 节）；
- 不进 `/actuator/health`：本仓库 `show-details: never`，接进去只是多一个永远 UP 的组件；
- 不改 24h 的调度间隔、不动订单侧（已做完）、不抽公共件到 `athena-common`。

## 10. 开发记录

落地清单：

- `StockReconciler` 加 `FAILED_METRIC = "athena.stock.reconcile.failed"`、`failedCounter`、
  `recordFailure()`（一行 `increment()`，注释写明「只有调度失败时调」）。
- `StockReconcileRunner.runScheduled()` 的 `catch` 里 `rounds.recordFailure(...)` 之后紧跟
  `reconciler.recordFailure()`——缓存与指标在同一处迈腿；`runLive()` 里一个字都没加。
- `deploy/monitoring/prometheus/rules/athena-stock-reconcile.yml`：文件头注释补 `failed` 与
  「`last.mismatch` 失败轮不更新」，新增 `AthenaStockReconcileFailed`（现在这个文件 2 条规则）。
- 新增 `deploy/monitoring/prometheus/tests/stock-reconcile-failed.test.yml` 三组用例：
  失败一次且持续 30 分钟要报、才 10 分钟不报、90 分钟（窗口外）自动停。
- `docs/runbook.md` 新增 `### AthenaStockReconcileFailed` 小节（两条 curl），并回 `Mismatch` 小节
  补「先看 Failed 有没有在响」。
- `README.md` 库存段补失败计数与告警名；`TESTING.md` 补用例段，告警 44 → 45、curl 40 → 42、规则用例 8 → 9 份。

与设计的偏差：

- 设计第 8 节只把规则交给 `verify.sh` 的语法校验，落地额外写了 promtool 用例。理由：`increase[1h]` +
  `for: 30m` 真正要表达的是「失败一次会响、一小时后自动停」，这是**语义**，`amtool check-config`
  只保证语法。把窗口改成 `[24h]` 或去掉 `for` 都不会让任何一个 Java 用例红。
- 设计里第 ③ 条变异（表达式改成 `> 100`）诚实地说「无用例可红」——实测确实如此，此类改动只能靠用例里
  的 `exp_alerts` 兜住（真正写错窗口/阈值时那三组会红），所以直接用用例替代了这条变异。

一个坑：新小节里写了两条 curl，`curl 示例` 从 40 变成 42 而不是 41（最初按一条算，`check_doc_numbers.py` 当场抓到）。
凡在手册里加处置步骤，先想清楚带几条 curl——这条数值是对账出来的，不是手填的。

实测：`promtool check config` → 该文件 2 rules；`promtool test rules tests/stock-reconcile-failed.test.yml` → SUCCESS；
`StockReconcilerTest` 8 例、`StockReconcilerControllerTest` 7 例全绿，stock 模块 105 条；`verify.sh --k8s-only` 退出 0。
