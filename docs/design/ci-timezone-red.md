# CI 红了 14 天

## 1. 目标

`maven.yml` 的 `verify` job 从 2026-12-10 起每次都是 failure，最后一次成功是 `a39920a`（12-10 07:11）。这段时间里本地一直绿：`mvn -B -Pexamples,extensions install` 在 Intel Mac 上是 BUILD SUCCESS，各模块单跑也全绿。外部验收环节等于一直是盲的——每件都说「验收通过」，但流水线在报错。

这一件不动业务代码，只做一件事：**找出流水线到底红在哪一步、哪一条断言**，然后修掉。

## 2. 现场

匿名能查到的（仓库是 public，`/repos/.../actions/runs` 与 `/commits/{sha}/check-runs` 不需要令牌）：

| 提交 | 时间 | job 结论 | 构建步骤（第 4 步）耗时 |
| --- | --- | --- | --- |
| `a39920a` | 12-10 07:11 | success | 154 秒 |
| `8169914` | 12-10 07:28 | failure | 约 250 秒 |
| `6ebedba` | 12-24 10:43 | failure | 95 秒 |

失败步骤固定是第 4 步「Build, check style and test」，第 5、6 步（打镜像、冒烟）因此一直 skipped。

拿不到的东西：`/actions/jobs/{id}/logs` 返回 403（日志接口对匿名一律要求令牌，public 仓库也一样），网页版日志要登录才能看。所以只有「哪一步红了」，没有「哪条断言红了」。

## 3. 怎么定位的

不靠日志，靠**在本地复刻出流水线的环境**：仓库挂进 `maven:3.9-eclipse-temurin-25` 容器（JDK 25 与 CI 同版本），`~/.m2` 也挂进去复用依赖，跑同一条命令。三个观察：

1. `-DskipTests install`：37 个模块 BUILD SUCCESS——编译、spotless、checkstyle 在 Linux 下都没问题，排除「格式/编译在别的平台红」；
2. `-pl :athena-gateway test`：81 条全绿，含 12-10 新加的 `GatewayRateLimitIntegrationTest`（Redis 容器 + 真实 Netty，14 秒）——排除「从 `8169914` 起红，所以是网关限流那条集成测试」；
3. `-Pexamples,extensions test`（带测试全量）：**第 14 个模块 `athena-component-reliable-message` 红了 4 条**，构建 fail-fast 停在那里。

```
[ERROR] OutboxArchiveTest.deletesOnlyExpiredSent:59 只有刚好越过 30 天的那条该被删 ==> expected: <1> but was: <0>
[ERROR] OutboxPatrolTest.countsOnlyStalePending:69 expected: <2> but was: <0>
[ERROR] OutboxPatrolTest.countsOnlyStaleSending:83 expected: <1> but was: <0>
[ERROR] OutboxPatrolTest.reportsOldestDeadAge:97 死信滞留应约 3 天，实际 230400 秒 ==> expected: <true> but was: <false>
```

230400 秒 = 64 小时 = 3 天 **减 8 小时**。这个 8 小时就是答案。

## 4. 根因：测试假定了「跑在上海时区」

两份测试造数据时写的是 `LocalDateTime.now(ZoneId.of("Asia/Shanghai"))`，然后把 `LocalDateTime` 直接塞进 `DATETIME` 列——**字面量写入，不经任何时区换算**，库里存的就是上海墙上时间。

而生产代码与归档器走的是另一条路：`JdbcOutboxStore.save` 与 `OutboxArchiver` 都用 `Timestamp.from(Instant)`，驱动把它写成字面量时要按 **JVM 默认时区** 换算。

于是：

- JVM 时区 = `Asia/Shanghai`（我的 Mac）：两条路径换算结果一样，测试绿；
- JVM 时区 = `UTC`（GitHub runner 的默认时区）：`Instant` 算出来的 cutoff 比上海墙上时间小 8 小时。测试插入的「30 天前」在库里是 `now-30d`（上海），归档器算出来的 cutoff 是 `now-30d-8h`（UTC），那行不算过期 → 一条也删不掉；「3 天前的死信」读回来变成 64 小时。

所以这不是生产 bug（同一路径写、同一路径读是自洽的），是**测试的可移植性缺陷**：它把「机器时区是上海」写进了数据。

## 5. 修法：跟着生产的路走，不是改时区常量

两种改法：

- 把 `ZONE` 换成 `UTC`：测试能在 CI 上过，但等于承认「生产写入是 UTC 字面量」——而生产实际是「按 JVM 默认时区换算」，换个 `-Duser.timezone` 就又对不上，治标；
- **改成 `Timestamp.from(Instant.now().minus(ago))`**：与 `JdbcOutboxStore.save` 同一条路径、同一个 API，写进去的字面量与读出来、比较时的换算永远一致，机器在哪个时区都对。

选后者。改动只有两份测试的 `insert` 辅助方法：`OutboxArchiveTest.insert(...)` 与 `OutboxPatrolTest.insert(...)`，顺带删掉不再使用的 `ZONE` 常量与 `LocalDateTime`/`ZoneId` 导入。

## 6. 为什么不是别的

- **不改 DDL**（`DATETIME` → `TIMESTAMP`）：`TIMESTAMP` 会被 MySQL 按会话时区再换算一次，历史数据要迁移，收益是把问题从应用层挪到数据库层，不解决「两个时区口径」本身；
- **不改生产代码统一成 `LocalDateTime`**：`Instant` 是这条链路的既有约定（`OutboxMessage.createdAt` 就是 `Instant`），改它要动存储层、调度器、指标，与本件无关；
- **不给 CI 加 `TZ=Asia/Shanghai`**：那是把缺陷藏起来——真部署到 UTC 的机器上，归档窗口就少 8 小时。

## 7. 验证

1. UTC 容器（`TZ` 默认 UTC，JDK 25，Maven 3.9）：`-pl :athena-component-reliable-message test` → **79 条全绿**（改之前 4 红）；
2. 同一容器跑 `-Pexamples,extensions test` 全量 → 见 §9；
3. 本机（`Asia/Shanghai`）跑同模块 → 仍全绿（改动不依赖时区，两边都得绿）；
4. 推送后看 `verify` job：这一步是真正的验收——流水线绿了才算修好。

## 8. 顺手补的观测

日志接口抓不到，所以给流水线加了自证：

- 构建输出 `tee mvn-build.log`，用 `PIPESTATUS[0]` 保住 mvn 的退出码（不让 `tee` 覆盖）；
- `if: failure()` 的「Publish failure summary」步骤把 `[ERROR]` 行、Reactor Summary、尾部 60 行与带 `FAILURE!` 的 surefire 报告摘出来，用 `GITHUB_TOKEN` POST 成这次提交的评论（评论匿名可读）；
- job 级 `permissions: contents: write` + 该步骤 `continue-on-error: true`：令牌只读时评论发不出去，但不能因此改变「构建失败」的结论。

（第一版没给 `permissions`，摘要步骤自己也失败了、评论一条没发出，见 §9 踩坑。）

## 9. 开发记录

### 事实

- 根因确认：`OutboxArchiveTest` 1 条 + `OutboxPatrolTest` 3 条，全部是「测试用本地字面量造时间、生产用 `Instant` 换算」的错配；
- UTC 容器里改前 4 红 / 改后 79 绿；单测改动共 2 个文件、4 处（两个 `insert` 方法 + 两处 import/常量）。

### 踩坑

1. **`grep -o '4\.0\.[0-9]*' | sort | tail -5` 会骗人**：`4.0.10` 按字符串排在 `4.0.5` 前面，`tail` 把它截掉了，看起来像「Central 上没有 4.0.10」。判断构件存在与否只能 `curl -o /dev/null -w '%{http_code}'` 打具体路径。
2. **用阿里云镜像的本地仓库复现不了 CI 的依赖问题**：`~/.m2` 里的东西是镜像下来的，CI 直连 Central。要复现只能在容器里挂空仓库重新拉——本机直连 Central 只有 20-40 kB/s，跑不完，放弃；这一条后来也不再需要（根因不在依赖）。
3. **本地全量 898 秒、CI 154 秒**：差 6 倍不是 CI「跳过了测试」，是 macOS 上 Docker Desktop 起一个 MySQL 容器要 30-60 秒、Linux 原生 3-5 秒。别拿本地耗时推「CI 上测试没跑」。
4. **`if: failure()` 的步骤也会失败**：摘要步骤第一版没声明 `permissions`，POST 评论 403，步骤本身红了（job 里多一个红叉，更难看出真正红的还是构建）。现在 `continue-on-error: true` + 打印返回码。
5. **`--network host` 在 macOS 的 Docker Desktop 上不生效**：容器里跑 Testcontainers 要靠 `--add-host host.docker.internal:host-gateway` + `TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal`，否则 sibling 容器的映射端口连不上。
## 10. 验收记录（写完文档之后的两件事）

- UTC 容器里 `-pl :athena-component-reliable-message test`：**79 条全绿**（改前 4 红）；
- 同一容器里再跑全量 `-Pexamples,extensions test`，第 14 个模块又红了 1 条：`JdbcOutboxStoreTest.staleSendingIsRecovered` 报
  `Communications link failure`（MySQL 容器连不上，30 秒超时）。同一条命令上一次跑该类 8 条全绿（1.2 秒）——这是
  容器里 sibling MySQL 映射端口的偶发抖动，与本次改动无关，也不是 CI 的现象（CI 上这个类一直是过的）；
- 本机（`Asia/Shanghai`）跑同模块：**79 条全绿**，改动不依赖时区，两边都得绿；
- 最终验收看 `verify` job 由红转绿。

## 11. 第二个原因：冒烟步骤在测「有没有注册中心」

时区修好之后 step4 转绿（空提交 `5771805` 的 step4 跑满约 800 秒 success），**整体仍然 failure**——失败点转移到第 7 步 `Smoke test gateway image`。这条路之前一直没被走到：12-10 起每次都在 step4 就死，第 6、7 步全是 skipped。

本地复现（`athena/athena-gateway:ci` + `SPRING_PROFILES_ACTIVE=k8s` + `EUREKA_CLIENT_SERVICEURL_DEFAULTZONE=http://127.0.0.1:9/eureka/`，与 CI 同参数）：

| 端点 | 状态 |
| --- | --- |
| `/actuator/health` | **503 DOWN** |
| `/actuator/health/liveness` | 200 UP |
| `/actuator/health/readiness` | 200 UP（9 秒就绪） |

聚合端点 DOWN 是因为它包含 `discoveryComposite`（Eureka 指向死端口，连不上就是 DOWN）；`readiness` 分组只含 `readinessState,gatewayRoutes`（`application.yml` 的 `management.endpoint.health.group`）。这一步把 Eureka 指向死端口，本来就是为了「不依赖注册中心也能起来」，再拿聚合端点当门槛，测的是「有没有注册中心」而不是「镜像能不能起来」。

改法：探 `readiness`，与 k8s 探针同一口径（`deploy/kubernetes/` 三份带 Pod 的清单里全是 liveness/readiness 分组，没有一处打聚合端点）；聚合状态只打印不设门槛，避免以后有人以为漏测了注册中心。

## 12. 摘要在错的位置

`Publish failure summary` 原来放在构建步骤之后、镜像步骤之前。GitHub 的步骤是顺序执行的，它执行时 job 还没失败，`if: failure()` 自然不成立——第 6、7 步挂掉时它是 **skipped**，一条评论也发不出来。挪到 job 最后一步，并补上 gateway 容器日志（镜像/冒烟失败时构建日志是绿的，真正的原因只在容器里）。

## 13. 最终验收

`44ac7e5`：`verify` job 的 7 个步骤全 success（`Publish failure summary` skipped，没有失败可发），12-10 以来第一次全绿。

顺带修正 `docs/design/README.md` 里「`deploy/kubernetes/` 里尚未加 `readinessProbe`」——三份清单早已接上，那条描述过时了。

### 踩坑（续）

6. **「step4 绿」不等于「流水线绿」**：`5771805` 的 step4 success 时整体仍是 failure，只看构建步骤会以为修好了。
7. **`if: failure()` 的步骤能覆盖哪些失败，由它所在的位置决定**：放在中间只能覆盖它之前的失败，放最后才能覆盖整个 job。
