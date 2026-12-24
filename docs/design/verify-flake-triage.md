# 跑挂了，摘要要能说出「这可能是抖动」

## 1. 目标

上一件在 `verify.sh` 起跑**之前**看同机还有谁在跑。可真正让人白忙的是跑挂**之后**那一刻：终端上只有
`expected: 200 but was: 503`、`ExceptionInInitializerError`、`Communications link failure` 这类症状，
判断「是代码坏了还是机器被挤了」得自己去翻 `TESTING.md`、再去 `ps` 一下——而跑挂的时候通常已经过了十五分钟，
人最想做的事是先怀疑自己刚才那段代码。

这件让失败摘要自己说一句：日志里出现这几类指纹时，补一段「这像是同机抖动，先单跑那个类再判断」。

## 2. 现场

2026-12-24 两次挂，摘要长这样：

```
-- 失败用例 --
[ERROR] com.spring.cloud.common.idempotent.IdempotentIntegrationTest.duplicateRequestRejected
    expected: 200 but was: 503
[ERROR] com.spring.cloud.point.service.adjust.PointAdjustHttpTest.appliesAndShowsInFlow
    java.lang.NoClassDefFoundError: Could not initialize class …
```

两段真实原因分别藏在日志深处（`Unable to connect to localhost/<unresolved>:59921`、
`初始化积分/去重表失败`），摘要里一个字都没有。已有的 `print_failures` 只做四件事：失败目标、
编译错误、失败用例、模块状态。

## 3. 口径

`print_failures` 之后追加一段，只在**命中指纹**时出现：

```
-- 这像是同机抖动，不一定是代码 --
   命中：Connection refused / Unable to connect to Redis
   判据：单跑失败的那个类通常就绿（TESTING.md「同一台机器上并行跑测试的抖动」）
   想知道当时有没有别的构建：./scripts/verify.sh --preflight-only
```

指纹表（扫整份日志，每类最多列一次）：

| 指纹 | 常见来源 |
| --- | --- |
| `Connection refused` | 容器起来了但端口没转发出来 |
| `Unable to connect to Redis` | 同上，幂等/限流组件的 IT |
| `Communications link failure` | MySQL 容器被挤掉 |
| `Could not create/start container`、`ContainerLaunchException` | Testcontainers 拉不起来 |
| `HTTP/1.1 header parser received no bytes`、`Connection reset` | 网关 IT 首个请求被断 |
| `初始化…表失败`（`<clinit>` 里建表） | 建表时连不上库 |

实现成一个纯函数：`failure_triage` 从 stdin 吃日志文本，命中就把「指纹 → 一行说明」打出来，退出码恒 0；
`print_failures` 负责把 `$LOG` 喂给它并加上前后两句话。

## 4. 为什么不按用例类名判断

把 `IdempotentIntegrationTest`、`PointAdjustHttpTest`、`GatewayRouteTimeoutIntegrationTest`、
`PointLotQueryIntegrationTest` 写进脚本最省事，但那是**症状的反面**：类名会改名、会拆分，新出现的抖动类
不会被覆盖；而「Connection refused」这种症状是容器层面的，跨仓库、跨组件都成立。`TESTING.md` 里已经按
症状记了四个案例，脚本按症状认，两边口径才一致。

## 5. 边界

- **只提示，不改退出码**：失败就是失败，`verify.sh` 仍然退 1。这段是给人看的，不是给流水线判的。
- **不自动复跑**：自动重跑失败类会把真正的偶发 bug 也盖掉，而且十五分钟的跑批里再插一轮复跑，时间不可控。
- **命中不等于抖动**：「连接池配错」「Redis 地址写错」也会 `Connection refused`。所以文案是
  **「先单跑那个类再判断」**，不是「肯定是抖动」。
- **满屏刷不出去**：每类指纹只列一次，最多六行。
- **编译错误时不出现**：编译都没过，日志里不会出现这些连接层症状，自然不命中。

## 6. 谁读谁写

| 位置 | 变化 |
| --- | --- |
| `scripts/verify.sh` | 加 `failure_triage`（纯函数）；`print_failures` 末尾调用；`--selftest` 一并跑 `failure_triage_selftest`（5 条） |
| `TESTING.md` | 「同机抖动」小节补一句「失败摘要会认这几类指纹」 |

顺手清一处：上一件改 `parallel_builds` 时在 awk 里留了两行重复注释（同一句「grep mvn」写了两遍），一并删掉。

## 7. 看得见吗

只在**构建失败**时出现在终端摘要里，成功路径一行不加；既不进日志文件，也不进任何指标。

## 8. 测试与验收

`failure_triage_selftest`（全在人造日志片段上，不依赖真跑）：

1. 含 `expected: 200 but was: 503` + `Unable to connect to localhost/…: Connection refused` → 命中
   端口那一类，并且只打一行；
2. 含 `初始化积分/去重表失败` → 命中建表那一类；
3. 干净日志（只有 `Tests run: 5, Failures: 0`）→ 不输出任何东西；
4. 编译错误日志（`COMPILATION ERROR : … .java:[12,3]`）→ 不输出（避免把编译问题说成抖动）；
5. 同时含三类指纹 → 三类各一行、顺序稳定（按指纹表顺序）。

反向自测：把 `Communications link failure` 拼成 `Communications link failur`，第 5 条必须红。

验收：`bash -n` 通过；`./scripts/verify.sh --selftest` 退出 0 且报「12 条」（7 条并发体检 + 5 条抖动识别）；
用第 30 件那份真实失败日志（`/var/folders/…/athena-verify-20261224-103518.log`）跑 `failure_triage`，
要能命中 `Connection refused` 与 `Unable to connect to Redis`；`./scripts/verify.sh --k8s-only` 仍退出 0。

## 9. 不做的事

- 不自动复跑失败类、不改退出码、不改构建命令；
- 不做失败聚类/统计、不写 HTML 报告、不发通知；
- 不动 `--preflight-only` 的判据（它看的是「现在有没有别的构建」，这段看的是「日志像不像被挤」）。

## 10. 开发记录

按第 3、5、8 节落地，整体没跑偏，记四处与设计不完全一致的地方。

**① 文案由 `failure_triage` 自己打全。** 第 3 节写的是「`print_failures` 加上前后两句话」，实现时
让纯函数一次输出四行（表头 + 命中 + 判据 + 出处），`print_failures` 只负责前面空一行。好处是自测
断言的就是用户真正看到的那四行，不用在测试里再拼一遍文案。

**② 没写成 awk 单趟。** 第 3 节说「扫整份日志」，最省事的是一个 awk 把六类正则跑一遍。但本机是
BSD awk，`. { }` 这类正则在多字节中文上不可靠，所以改成 `mktemp` 收 stdin、再逐条 `grep -q`
（前五类是纯 ASCII，最后一类 `初始化.*表失败` 也只需要跨同一行的任意字节）。日志十几兆时六次 `grep`
仍然是毫秒级，且只发生在失败路径上。

**③ 第一次变异验证是假的。** 按第 8 节「把 `Communications link failure` 拼错」去改，第一次改成
`Communications link failur`——少一个 `e`，可它仍是原串的**前缀**，`grep` 照样命中，自测全绿，
差点得出「断言太松」的错误结论。改成 `Communications lnk failure`（中间少字母）才在第 5 条
`三类同现时应各一行、按指纹表顺序` 上红。教训：拼错式变异要往**中间**改，别动结尾。

**④ 自测汇总多了一行。** 原来是两个函数各报一句（`[preflight] 7 条`、`[triage] 5 条`），再加一行
`[selftest] 12 条 OK（7 条并发体检 + 5 条抖动识别）` 收口，省得以后加检查时有人只数最后一行。

验收记录：`bash -n` 通过；`--selftest` 退出 0 并报 12 条；第 30 件那份 IDEM 挂掉的日志
（`athena-verify-20261224-103518.log`）跑出「命中：Connection refused / Unable to connect to Redis」，
与当时的现象一致；POINT 那份（`…104125.log`）命中五类（那次 Docker VM 确实被挤得最惨）；
人造摘要日志端到端能看到这一段、干净日志一行不加；`--k8s-only` 退出 0。
