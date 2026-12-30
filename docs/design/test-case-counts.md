# 1002 条这个数是数出来的，不是记下来的

`TESTING.md` 的基线句长这样：

> **1002 条全绿**——common-core 1 / common-web 6 / … / stock 163 / point 160 / alert 271

17 个模块，每项一个数，外加合计。它回答的是「这次改动真的跑过吗、跑了多少」，读的人据此判断
一件事有没有被验证过。

这串数字是**上一轮构建的读数**。每加一条用例，就要在 17 个位置里找到那个模块改它、再把合计加一；
改漏了没人喊，改错了更糟。本项目已经踩过一次：文档写 986、CI 实际 1000——redis 的 4 条与
circuitbreaker-sentinel 的 10 条只在 CI 跑，本地 `mvn verify` 少这 14 条，于是「本地全绿」是假的
（见 [本地 986、CI 1000](build-reactor-coverage.md)）。那次是把两侧对齐了，但数字仍然靠人记。

## 判据

`scripts/check_test_cases.py`：

1. 从 `TESTING.md` 读 `**N 条全绿**——a 1 / b 6 / …` 这一句（句子变了就不管——只认这一句，
   不猜意图，`check_doc_numbers.py` 也是这个口径）。
2. 从 `**/target/surefire-reports/*.txt` 数每个模块的 `Tests run:` 求和。模块名取 artifactId
   去 `athena-` 前缀、去 `-service` 后缀；文档里的短名按「模块名以它结尾」匹配——`idempotent`
   对 `component-idempotent`、`component-redis` 对 `component-redis`（历史写法不统一，硬编码
   映射会在下次改名时失效，所以取唯一后缀匹配，命中不唯一就报歧义）。
3. 逐模块数与合计都要对上；报告里有用例但基线句里没列的模块也报。
4. 报告不全就跳过——本地 `-m` 单模块、`--k8s-only`、刚 `clean`，都只会有 0~几个模块的报告。
   它的结论只在「全量构建之后」才成立，用不完整的数据判红是假红。
5. CI 用 `-Pexamples,extensions` 会多构建 9 个模块（`examples` 4 个服务 + `extensions` 里 5 个
   无测试组件），它们今天都没有用例、不产生报告，与本地口径一致；哪天给 `examples` 加了测试，
   报告会多出模块、门禁要求基线句跟着加——这是想要的，两侧口径那时才需要重新对齐。

命令：

```bash
python3 scripts/check_test_cases.py --root .
python3 scripts/check_test_cases.py --root . --selftest
```

当前读数：`[test-cases] 文档基线 1002 条 / 17 个模块；surefire 报告 17 个模块、合计 1002 条；报出 0 条`。

## 为什么不是「读构建日志」

`verify.sh` 现在是从 mvn 日志里 grep 模块汇总行来打印「各模块用例数」的。门禁不沿用这条路：
日志要落成文件、路径随调用方变、`tee` 与 `grep` 的缓冲会让行序错乱，而 surefire 报告是 maven
自己写的结构化产物，一个测试类一个 `.txt`，第一行固定 `Tests run: N, …`，与日志格式解耦。
代价是它依赖 `install` 真的跑过测试——所以这条门禁放的位置必须在构建之后（本地 `check_scripts`、
CI 的 `Build` 之后）。

## 落地

* 接线：`verify.sh` 的 `check_scripts` 段（`check_test_class_names` 之后——两者都在守文档与产物的
  一致性，一个守名字、一个守数字）；`maven.yml` 的 `Check test case counts`，放在
  `Build, check style and test` 之后、`Build runtime images` 之前，注释写明为什么不能往前挪。
* `[gate-wiring]` 29 → **30**、`[gate-docs]` 30/30。
* 自测 8 种：逐模块与总数都对 / 合计对不上 / 单模块数与报告不符 / 报告不全时跳过 / 没有报告时跳过 /
  没有基线句时跳过 / 报告里有基线句没有的模块 / 短名指向多个模块（歧义）。

## 验收

1. 真实仓库：`[test-cases] 文档基线 1002 条 / 17 个模块；surefire 报告 17 个模块、合计 1002 条；报出 0 条`、`OK`。
2. 反向三条在真实仓库上精确变红：
   * `alert 271` 改成 `alert 270` → 「alert 写着 270 条，athena-alert-service 的 surefire 报告是 271 条」；
   * `1002` 改成 `1003` → 「写着合计 1003 条，列出的模块加起来是 1002 条」；
   * 基线句里漏掉 `user 11` → 两条：「合计 1002 条，列出的模块加起来是 991 条」+「这些模块有用例、
     但基线句里没有它们：athena-user-service」。
3. `--selftest` 8 种全判对。

## 不做

* **不判「用例数该是多少」**。加了 3 条就是 3 条，门禁只要求文档跟上，不评价测试写得够不够。
* **不查 `Skipped` / `Failures`**。`Tests run` 是 maven 的口径，跳过与失败由构建本身判红，
  这里重复统计只会让两个数打架。
* **不parse `-Dtest=` 单跑的局部结果**。报告不全就跳过，宁可放过也不假红。
* **不把数字写进代码或 yaml**。基线句是给读文档的人看的，数字的唯一来源是构建产物；
  挪到配置文件只是把「两处」变成「三处」。
