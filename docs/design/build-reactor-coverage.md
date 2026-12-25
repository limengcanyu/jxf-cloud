# 本地 986、CI 1000：同一次提交两套口径

## 1. 现象

同一个仓库、同一份代码，两条命令跑出两个数：

| 谁 | 命令 | 模块 | 用例 |
| --- | --- | --- | --- |
| 本地验收 | `mvn verify` | 24 | **986** |
| CI | `mvn -B -Pexamples,extensions install` | 32 | **1000** |

差的那 14 条来自 `extensions/` 里两个带测试的模块：`athena-component-redis` 4 条、`athena-component-circuitbreaker-sentinel` 10 条。

根 `pom.xml` 的 profile 注释写得很清楚——「默认不构建：`mvn -Pextensions ...`」。CI 确实传了，本地没人传。

所以问题不是「这些测试从没跑过」——**CI 一直在跑**。问题是**本地验收比 CI 少跑 14 条**。

## 2. 后果：本地绿不代表 CI 绿

单向的缝，但两侧都疼：

- **假绿。** 你改坏了这 14 条里任何一条，本地 `mvn verify` 全绿，你有理由相信「过了」；push 上去 CI 红，一次往返。
- **没有反馈。** 你改的是 `athena-component-redis` 或 sentinel 那两个模块，本地跑 `mvn verify` 根本不进它们——改完连编译都没人替你看。

而 TESTING.md 里写的基线是 986。这个数字被当成「当前质量状态」反复引用，却和 CI 实际执行的范围不是一回事。

## 3. 实测：先证明这 14 条本身是好的

在下判断之前先跑一遍，确认是「本地少跑」而不是「跑起来是红的」。

`mvn -o -Pextensions test`：**32 个模块、1000 条、BUILD SUCCESS**。

extensions 侧明细：

| 测试类 | 条数 |
| --- | --- |
| `CircuitBreakerIntegrationTest` | 1 |
| `CircuitBreakerAutoConfigurationTest` | 3 |
| `CircuitBreakerConflictGuardTest` | 2 |
| `FallbackResultsTest` | 4 |
| `RedisServiceTest` | 4 |

前四行属于 `athena-component-circuitbreaker-sentinel`（合计 10），最后一行属于 `athena-component-redis`（4），与 986 + 14 = 1000 对得上。

结论：这 14 条是好的，缺的只是本地的执行入口。

## 4. 判据

一个模块该不该进默认 reactor，只看一件事：**它有没有测试**。

- **有测试** → 必须有默认执行入口。测试的全部价值在「每次改动都会被跑一遍」，跑不到就等于没写；何况这里 CI 跑得到、本地跑不到，等于把人往假绿上引。
- **无测试** → 只有编译价值。留在 profile 里按需构建即可，不必挤进默认构建。

按这个判据过一遍 `extensions/` 的 8 个子目录：

| 模块 | main | test | 处置 |
| --- | --- | --- | --- |
| `athena-component-redis` | 3 | 1（4 条） | **进默认 reactor** |
| `athena-component-circuitbreaker-sentinel` | 5 | 3（10 条） | **进默认 reactor** |
| `athena-component-kafka` | 5 | 0 | 留 profile |
| `athena-component-rabbitmq` | 3 | 0 | 留 profile |
| `athena-component-rocketmq` | 4 | 0 | 留 profile |
| `athena-component-mongodb` | 2 | 0 | 留 profile |
| `athena-component-elasticsearch` | 2 | 0 | 留 profile |
| `athena-component-circuitbreaker-resilience4j` | 0 | 0 | 见 §10 |

## 5. 为什么能直接挂进根 reactor

关键前提：这两个模块的 `<parent>` 都是**根** `athena-cloud`，不是 `athena-extensions` 聚合 pom。

```xml
<parent>
    <groupId>org.athena</groupId>
    <artifactId>athena-cloud</artifactId>
    <version>1.0.0-SNAPSHOT</version>
    <relativePath>../../pom.xml</relativePath>
</parent>
```

`relativePath` 指向根 pom，所以只要在根 `<modules>` 里写对路径，继承链就成立——不用改 parent，不用动目录结构，一行 module 路径就够。

## 6. 改动

**根 `pom.xml`**：在 `components/` 段之后追加两行，并把取舍理由写在注释里：

```xml
<module>extensions/athena-component-redis</module>
<module>extensions/athena-component-circuitbreaker-sentinel</module>
```

**`extensions/pom.xml`**：移除这两个 module。否则同一个模块存在两个入口（默认 reactor 一个、profile 一个），`-Pextensions` 会把它算两次。

改完之后 `extensions/pom.xml` 只剩 5 个无测试模块，语义变清楚了：**profile 里放的全是「只有编译价值」的东西**。

CI 的命令不动，仍是 `-Pexamples,extensions`——它本来就在跑全量，现在只是本地也追平了。

## 7. 为什么没选另外两条路

**把本地验收也改成带 profile。** 那就变成靠人记：「跑验收记得加 `-Pexamples,extensions`」。记不住的命令等于不存在，而且 `-Pexamples` 会把 4 个演示服务拖进每次本地验收，跟本地要验的东西无关。**约定管不住遗忘，只有默认行为管得住。**

**整体并入默认 reactor（含 5 个无测试模块）。** 只增加编译时间，不增加任何验证。更麻烦的是语义：它们代表「可能接、还没接」的中间件，出现在默认构建里容易让人误以为项目已经在用 Kafka / RocketMQ / MongoDB。

选中的方案只多 14 条，构建时间增加约 5 秒（redis 2.8s + sentinel 2.0s）。

## 8. 验收

本地 `mvn -o verify`：**26 个模块、1000 条、BUILD SUCCESS、17:26**。

基线 986 → 1000（+14），模块 24 → 26。逐模块核对：

| 模块 | 件 49 后 | 本轮 | 变化 |
| --- | --- | --- | --- |
| common-core | 1 | 1 | — |
| common-web | 6 | 6 | — |
| common-security | 2 | 2 | — |
| mybatis-plus | 1 | 1 | — |
| idempotent | 23 | 23 | — |
| ratelimit | 20 | 20 | — |
| circuitbreaker | 10 | 10 | — |
| reliable-message | 79 | 79 | — |
| reliable-message-kafka | 45 | 45 | — |
| **component-redis** | **不跑** | **4** | **+4** |
| **circuitbreaker-sentinel** | **不跑** | **10** | **+10** |
| gateway | 81 | 81 | — |
| user | 11 | 11 | — |
| order | 115 | 115 | — |
| stock | 163 | 163 | — |
| point | 158 | 158 | — |
| alert | 271 | 271 | — |
| **合计** | **986** | **1000** | **+14** |

只多了这两行，其余 15 个带用例模块的数字一个没动——说明挂进根 reactor 没有意外带入或排掉任何用例。

改后 CI 会构建 35 个模块（默认 26 + examples 4 + extensions 剩 5），用例数仍是 1000，与本地一致。

## 9. `examples/` 与 `examples/redisson`

`examples/` 下 4 个服务（`athena-micro-service1/2/3`、`athena-ddd-service`）**全部 0 测试**，属于演示代码。按 §4 的判据，它们留在 profile，CI 继续带着跑。

「留在 profile」这个承诺也得是真的，所以实测了一次：`mvn -o -Pexamples -DskipTests compile` → 4 个服务全部 SUCCESS、BUILD SUCCESS。入口可用。

另外发现一处：`examples/redisson` 是 **49 个 git 跟踪的 `.java` 文件，但没有 `pom.xml`，也不被 `examples/pom.xml` 引用**。目录里是 Redisson 官方的集合 / 锁 / 队列用法示例（`example/collections/BlockingDequeExamples.java` 这类），从写下之后从未编译过——`-Pexamples` 也带不进去。

处置：本轮**不动它们**（删代码不在本件范围），但在这里点明——想找 Redisson 用法可以看，但要知道它们不在任何构建里，API 可能已经和项目依赖的版本对不上，拷走之前先自己编一遍。

## 10. 明确不做

- **不给 examples 的 4 个服务补测试。** 它们是演示代码，不是产品模块；补测试没有对应的行为风险可挡。
- **不把 5 个无测试的扩展组件挂进默认 reactor。** 见 §7。
- **不改 CI 命令。** 它已经在跑全量，本件要补的是本地那一半。
- **不删 `examples/redisson` 的 49 个文件。** 属删除类改动，与本件的「执行入口」目标无关，单独议。
- **不动 `athena-component-circuitbreaker-resilience4j` 残留目录。** 它是 git 未跟踪的纯 `target/` 空壳（0 个 java 文件），不在版本库里，不影响任何构建。

## 11. 实测记录

| 项 | 命令 | 结果 |
| --- | --- | --- |
| 改前，带 profile（= CI 那条路） | `mvn -o -Pextensions test` | 32 模块，1000 条，BUILD SUCCESS |
| 改后，默认（= 本地那条路） | `mvn -o verify` | 26 模块，1000 条，BUILD SUCCESS，17:26 |
| examples 编译 | `mvn -o -Pexamples -DskipTests compile` | 4 服务 SUCCESS，BUILD SUCCESS |
| 默认 reactor 规模 | `mvn -o validate` | 26 个 `Building` 行 |

改前带 profile 是 1000，改后不带 profile 也是 1000——这两行合起来才是本件要的结果：**本地那条路追上了 CI 那条路**。
