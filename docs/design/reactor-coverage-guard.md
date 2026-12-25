# 有测试的模块必须在默认 reactor

## 1. 为什么还需要这条门禁

第 50 件把 `extensions/` 里两个带测试的模块挂进了默认 reactor，消掉了「本地 986、CI 1000」的假绿。修完留下一条不变量：

> 任何有 `src/test/java` 下 `.java` 文件的模块，路径必须出现在根 `pom.xml` 的默认 `<modules>` 里。

问题是**不变量本身没人守**。下次往 `extensions/` 再加一个带测试的组件、只注册进 profile，同样的假绿会原样重现——而且这次连线索都没有：986 / 1000 这两个数字已经被 1000 顶替，没有第二个数字能提示「你少跑了」。

这类缺陷的特征是**没有任何一次构建会失败**：测试代码编译得过、跑起来也是绿的，只是没人跑。所以只能靠静态对账，不能靠跑。

## 2. 判据

只查一件事：**这个模块有测试文件吗？它在不在默认 reactor 里？**

- **有测试 + 在默认 reactor** → 通过。
- **有测试 + 只在 profile 里** → 违规。本地 `mvn verify` 不会进它，CI 带 `-P` 才进得去——正是假绿的形状。
- **有测试 + 哪里都没注册** → 违规。比上一条更糟，连 CI 都不跑。
- **没有测试 + 只在 profile 里** → 通过。这类模块只有编译价值，留在 profile 是合理设计（`extensions/` 剩下 5 个中间件组件、`examples/` 4 个演示服务都属这类）。

「有测试」的判定：该模块目录下 `src/test/java` 子树里有 `.java` 文件。只有 `src/main` 的不算，只有资源文件的不算。

## 3. 实现

`scripts/check_reactor_coverage.py`，约 280 行，只用标准库（`xml.etree` 读 pom、`os.walk` 扫目录）。

三步：

1. **读 pom 树。** 只认 `<project>/<modules>` 与 `<project>/<profiles>/<profile>/<modules>` 两处，其它位置出现的 `module` 标签不管。得到「默认集合」与「profile 集合」。
2. **递归展开聚合 pom。** 根 `pom.xml` 里列的是完整相对路径（`components/athena-component-idempotent`），而聚合 pom 里列的是相对**自己**的路径。所以展开时要带「当前 pom 所在目录」这个基准。
3. **扫测试文件，逐模块对账。** 沿整棵子树找 `src/test/java` 这一段，取它之前的路径段作为模块目录，累计 `.java` 数量。

`profile 集合 - 默认集合` 才是「只在 profile 里」——有些模块可能既在默认又在 profile（第 50 件之前就是这种双入口），那不算违规。

## 4. 三个实现坑（都是实测踩出来的）

**① `src/test/java` 那一层通常一个 `.java` 都没有。**

第一版在 `src/test/java` 这一层数文件，真实仓库跑出来「0 个模块带测试（0 个测试文件）」——因为测试文件都在包目录下面（`src/test/java/com/spring/cloud/...`），那一层只有包目录。改成沿子树累计后立刻是 17 个模块、158 个文件。

这个 bug 危险性在于：门禁报「全部通过」，而它其实什么都没看见。**一条永远不红的门禁比没有门禁更坏。**

**② 聚合 pom 的 `modules` 相对它自己，不是仓库根。**

第一版统一按仓库根拼路径。真实仓库里 `examples/pom.xml` 写的是 `<module>athena-micro-service1</module>`，按根拼成 `<root>/athena-micro-service1`（不存在），实际应是 `<root>/examples/athena-micro-service1`。结果默认集合少一个（25 而不是 26 个子模块），`examples` 的子模块全被算成「哪里都没注册」。

selftest 也是被这个 bug 逼出来的：它一开始把 `m-agg/m-child` 判成违规。

**③ 不检查 module 路径是否存在。**

展开时即使目录不存在也照样加进集合。理由是「模块路径写错」应该由 Maven 自己报错（`Child module ... does not exist`），门禁不该重复管、也不该因为它猜得更准而掩盖 Maven 的报错。这条在 selftest 里被写成了断言。

## 5. selftest 覆盖四种情形

`--selftest` 在临时目录里造一棵最小 pom 树，验证四种判断都对：

| 情形 | 期望 |
| --- | --- |
| 直接在默认 modules 里、有测试 | 通过 |
| 被默认 reactor 的聚合 pom 递归带到、有测试 | 通过 |
| 只在 profile 的聚合 pom 里、有测试 | **报红** |
| 哪里都没注册、有测试 | **报红** |
| 只在 profile、没有测试（只有 `src/main`） | 通过（不报） |

另加一条：把违规那个模块挂进默认 modules 之后，必须立刻只剩「哪里都没注册」那一条——证明报红不是常开的。

selftest 里描述性的期望值也踩过一次：把测试文件写到 `p-sub-test/` 而不是 `p-agg/p-sub-test/`，于是「聚合递归」那一路根本没被覆盖到，但断言碰巧还是绿的。**selftest 的目录布局必须和 module 路径严格对应**，否则测的是另一棵树。

## 6. 反向验证：退回到第 50 件之前，它必须报红

这是本件最关键的证据。把 `pom.xml` 与 `extensions/pom.xml` 临时退回到第 50 件改前的状态（两个模块放回 profile），跑门禁：

```
[reactor] 默认 23 个模块、profile 另 13 个；17 个模块带测试（158 个测试文件）
[reactor] FAILED extensions/athena-component-circuitbreaker-sentinel 有 3 个测试文件，但只在 profile 里（进不了 mvn verify）
[reactor] FAILED extensions/athena-component-redis 有 1 个测试文件，但只在 profile 里（进不了 mvn verify）
```

两条精确命中，还带上了「进不了 `mvn verify`」这句结论——正是要防的事。

还原后再跑：默认 25、profile 11、17 个模块带测试、`OK`。

「默认 25」不含根 `pom.xml` 自己：`mvn validate` 打印 26 个 `Building` 行，其中一行是根聚合 pom，所以子模块是 25 个。

## 7. 接在哪里

**本地**：`scripts/verify.sh` 的 `check_scripts` 段末尾，紧跟 `check_release_params` / `check_release_reads` 两个静态对账之后，一样是「先查、再自测」两行。门禁和自测都过才算过——**自测不过说明门禁自己坏了，那和违规一样致命**。

**CI**：`.github/workflows/maven.yml` 里单独一步 `Check reactor coverage`，放在 `Build, check style and test` **之前**。只读 pom，不编译，几毫秒；放最前面是为了让这类违规在建 17 分钟之前就失败。

不只放 CI：`scripts/verify.sh` 是本地验收入口，两条路都要守。CI 那份是给「忘了跑 verify.sh 直接 push」兜底的。

## 8. 明确不做

- **不检查 profile 里的模块有没有测试。** 有测试就进默认，是 §2 的判据；反过来的「在默认里但没测试」不违规——`athena-bom`、`athena-service-parent`、`athena-eureka-server` 这些本来就没有测试。
- **不检查测试文件是否真的被 surefire 收进去。** 那是 `mvn verify` 的职责，跑一遍就知道；静态猜会误报（`@Disabled`、命名不匹配 `*Test`、surefire 的 includes 配置都会影响）。
- **不检查模块是否被别的模块依赖。** 无关——没被依赖的模块照样可以有测试，`extensions/` 那两个就没人依赖。
- **不加白名单。** 目前真实仓库零违规，不需要「这条先放行」的机制。真出现需要放行的情况，再讨论是改 pom 还是加例外。

## 9. 实测记录

| 项 | 命令 | 结果 |
| --- | --- | --- |
| 自测 | `python3 scripts/check_reactor_coverage.py --root . --selftest` | 四种情形全判对 |
| 真实仓库 | `python3 scripts/check_reactor_coverage.py --root .` | 默认 25、profile 11、17 个模块带测试（158 文件）、`OK` |
| 反向验证（退回第 50 件前） | 同上 | 精确报出 2 条违规，`rc=1` |
| 还原后 | 同上 | `OK`、`rc=0`、`git status` 干净 |
| 脚本语法 | `bash -n scripts/verify.sh` | OK |
| workflow 语法 | `yaml.safe_load` 解析后列步骤 | 7 步，`Check reactor coverage` 在构建之前 |
| 全量回归 | `./scripts/verify.sh --no-k8s`（37 模块，带 `-Pexamples,extensions`） | `BUILD SUCCESS`、1000 条、`[reactor] OK` + 自测 OK，其余门禁（monitoring / metrics / runbook / docs / release-params / release-reads / alertmanager / silence / smoke）全过 |

