# 文档里点名的测试类，仓库里没有

设计文档的「验证计划」一节，是人还没写代码时写的打算：`AlertNotifyPropertiesTest` 会验三个构造期校验、
`StockLedgerSchemaTest` 会逐条断言三个 CHECK 真的在库里生效。等代码写完，类名常常变了——校验并进了
`AlertWebhookNotifierTest`、CHECK 断言落在 `StockLedgerIntegrationTest` 里。改的只是 `.java` 文件名，
**没有一处会去动那个「验证计划」**，于是文档里就留下一批不存在的类名，而且看起来比代码更可信。

读者拿到这批名字的下一步通常是 `mvn -Dtest=<名字> test`，得到的是
`No tests were executed` —— 一个不算失败、也不算成功的结论。他面前有两条路：以为自己敲错了，或者
以为这件事没人测。哪一种都比「文档少写一句」更贵。

## 为什么是这一条

盘查 `docs/`、`README.md`、`TESTING.md` 里出现的全部测试类名（648 处引用、130 多个不同的类），
**9 个在仓库里找不到**：

| 文档点到的名字 | 真实落点 | 怎么分家的 |
| --- | --- | --- |
| `AlertNotifyPropertiesTest` | `AlertWebhookNotifierTest` | 「url 为空 / 不是 http / timeout 非正 → 构造期抛」这三条并在 notifier 的启动校验里 |
| `AlertReceiptNotifyTest` | `AlertNotifyIntegrationTest` | 去掉了「Receipt」，重投语义与首发语义放进了同一个真库用例 |
| `AlertNotifyRetryArchiverTest` | `AlertNotifyRetryArchiverIntegrationTest` | 加了 `Integration`：它要起 Testcontainers MySQL，不是单测 |
| `AuthWhitelistMetricsTest` | `AuthGlobalFilterTest` | 计数发生在 filter 里，跟着被测对象改名 |
| `StockDeductQueryIntegrationTest` | `DeductQueryServiceTest` | 没有真库也没有真 HTTP，落成单测后名字里的 `Integration` 不成立了 |
| `StockLedgerSchemaTest` | `StockLedgerIntegrationTest` | CHECK 约束的断言本来就写在账本集成测试里，从未单独成类 |
| `StockSchemaCheckControllerTest` | `StockSchemaControllerTest` | 控制器叫 `StockSchemaController`，测试跟着对象名 |
| `FlashSaleServiceTest` | 不在本仓 | 「同一台机器上还有谁在跑测试」的举例，讲的是 yichen-mall |
| `SubcontractTest` | 不在本仓 | 同上，讲的是 yichen-erp |

前 7 个是文档没跟上代码，后 2 个是**本来就不该在本仓**的名字。这条门禁要同时容得下这两种。

## 判据

`scripts/check_test_class_names.py`：

1. 从 `docs/**/*.md`、`README.md`、`TESTING.md` 里抽测试类名：正则
   `(?<![-@\w])([A-Z][A-Za-z0-9]*Tests?)\b`。前一个字符是 `-` 或 `@` 的不算——这样
   `-DskipTests` 与 `@SpringBootTest` 不会变成「不存在的类」。
2. 每个名字都要在 `src/test/java` 下找到同名 `.java`（比对文件名，不比包路径：同一个类名出现在
   多个模块也算存在，重名由别的规矩管）。
3. 例外写在 `docs/test-class-waivers.txt`，一行「类名 空格 理由」。双向校验：豁免的组合再也没被
   文档提到时报「豁免过期」，没写理由也报——否则豁免清单会慢慢变成「凡是红的就加一行」。
   表里现有两类：别的仓库的类（`verify-preflight` 的「同一台机器上还有谁在跑」）、以及本文档自己
   逐条写出的旧名（讲改名历史必须提到不存在的那一侧）。
4. `Test` / `Tests` / `IntegrationTest` 单独出现时不算类名——「抽成 `IntegrationTest`」说的是构词
   后缀，不是某个类。
5. 不做反方向：文档不必列出全部测试类，只要求「提到了就存在」。

命令：

```bash
python3 scripts/check_test_class_names.py --root .
python3 scripts/check_test_class_names.py --root . --selftest
```

当前读数：盘查时 648 处引用、9 个找不到；改完并登记豁免后报出 0 条。读数里的「提到多少处」会随文档自身变动——本文档每多写一次旧名，「找不到」的计数就涨一次——所以门槛不设数量，只看报出 0 条。

## 落地时改了什么

7 个类名按上表逐个换成真实落点（`stock-ledger.md` 那张表里两行指向同一个类，第二行补了
「真库，schema 部分」区分覆盖点）；9 个名字登记豁免（2 个外仓举例 + 7 个本文档要写的旧名）。
`check_test_class_names.py` 自测 8 种：

* 类名真实存在 → 绿
* 点名的类不存在 → 红
* 豁免后放行 → 绿
* 豁免过期（文档里已不提）→ 红
* 豁免缺理由 → 红
* 命令行参数 `-DskipTests` 不算类名 → 绿
* 后缀词 `IntegrationTest` 单独出现 → 绿
* 注解 `@SpringBootTest` 不算类名 → 绿

接线：`verify.sh` 的 `check_scripts` 段（`check_gate_docs` 之后）、`maven.yml` 的
`Check test class names` 步骤；`[gate-wiring]` 28 → 29、`[gate-docs]` 29/29。

## 验收

1. 门禁本体：`python3 scripts/check_test_class_names.py --root .` 出 `OK`、`EXIT=0`。
2. 反向三条精确变红：
   * 把 `stock-schema-check.md` 的名字改回 `StockSchemaCheckControllerTest` → 报 1 条，指到该文件；
   * 删掉 `docs/test-class-waivers.txt` 里 `SubcontractTest` 那行 → 报 1 条，指到 `verify-preflight.md`；
   * 往豁免清单里加一行早已不存在的类名 → 报 1 条「豁免已经没用了」。
3. `--selftest` 8 种全判对；`verify.sh --k8s-only` 全绿。

## 不做

* **不校验「文档描述的行为真的在那个类里断言」**。这件事只有人读得出来：`AlertNotifyPropertiesTest`
  的三条断言确实在 `AlertWebhookNotifierTest` 里，但脚本只能确认类存在，不能确认 `@DisplayName`
  覆盖了那三点。门禁守的是「照着跑不会空跑」，不是「断言写对了」。
* **不要求文档列全测试类**。`TESTING.md` 只点名了 130 多个里的一部分，剩下的靠 `mvn test` 的读数，
  要求列全会把文档变成一份需要随每次重构同步的清单。
* **不查 import、包名、类里的方法名**。同一个类名在多个模块各有一份是允许的，判存在即可。
* **不管非测试类的类名**（`StockSchemaCheckService` 这类）。它们出现在文档里的频率低、改名少，
  真要管得连「类名在哪个包」一起对，成本不划算。
