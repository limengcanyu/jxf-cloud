# 诊断说这是抖动，可失败的是死锁

## 为什么做

2026-12-29 第 79 件的第一遍全量，唯一失败是 `PointDeductServiceTest.concurrentSameDeductNo`：

```
org.springframework.dao.CannotAcquireLockException: SQL [INSERT INTO point_flow(...)];
Deadlock found when trying to get lock; try restarting transaction
```

`verify.sh` 的失败诊断给出的结论是：

```
-- 这像是同机抖动，不一定是代码 --
   命中：Connection refused / 网关首个请求被断（header parser received no bytes）
   判据：单跑失败的那个类通常就绿（TESTING.md「同一台机器上并行跑测试的抖动」）
```

两条命中都与这次失败无关。查了一遍日志：

- `Connection refused` 出现 6 次，全部来自**通过的**用例：`athena-gateway-downstream-it` 里 `DownstreamFailureFilter` 打「下游调用失败，已转成 503：route=dead-api」（用例故意请求一个不可达路由）、`OrderKindAudit` 打「没查成订单 kind 体检……不影响启动」（启动期刻意容错）。
- `header parser received no bytes` 出现 **0 次**。真正的命中是同一行判据里 `|` 后面那个 `Connection reset`，而提示文案只写前一个名字。

即两处失真同时暴露：

1. **归因错**：诊断只问「日志里有没有这个串」，不问「它是不是失败的原因」。而这份日志里，连接层的串是别人的正常路径，锁才是失败本身。
2. **文案错**：一条判据的正则里并了两个指纹，命中清单却只报第一个的名字。

**为什么这条归因错比不给结论更糟**：它给的建议是「单跑那个类通常就绿」——而死锁恰恰是单跑必绿、并发才现的一类，是**最不能**用「单跑绿」结案的问题。照着这条建议走，等于把唯一一次有效现场抹掉。

还有一层成本：`should_auto_rerun()` 复用 `failure_triage`，只要它输出非空就自动重跑一次全量。误判成抖动 → 白跑 18 分钟，而且第二遍大概率也绿（死锁是概率出现），于是「重跑绿了」被当成证据，事情就这么过去了。

## 在哪跑

`scripts/verify.sh` 的 `failure_triage()` 与 `should_auto_rerun()`，跟着每次 `verify.sh` 跑；`failure_triage_selftest()` 随 `--selftest` 与每次 `verify.sh` 开头跑。

## 判据与口径

一条判据拆成三件事，核心是**先分类，再出话**：分类只算一次，两处（给人看的结论、给脚本用的重跑判定）消费同一份结论，不再各自 grep。

- **判据 A｜锁症状压制连接层**。认出 `Deadlock found when trying to get lock`、`Lock wait timeout exceeded`、`CannotAcquireLockException` 任一，就只报这一类，结论改成「这是顺序敏感失败，单跑绿不算数」，**不列**连接层命中，且**不触发**自动重跑。
  - 不把 `Duplicate entry ... for key` 算进来：本仓的幂等路径（`insertFlow` 捕 `DuplicateKeyException`）本来就会打这个串，算进来会天天误报。
- **判据 B｜指纹与名字一一对应**。`Connection reset` 与 `HTTP/1.1 header parser received no bytes` 拆成两条独立指纹、各自有名字，命中哪个报哪个。
- **判据 C｜已知容错噪音不算证据**。`Connection refused` 只出现在带「已转成 503」或「不影响启动」标记的行里时，不作为抖动证据——这些是本仓刻意容错的路径，它们打出来的 refused 与失败无关。反过来，只要有一条不带这类标记的 `Connection refused`，仍然按抖动报（防止这条判据把真抖动放过去）。

分类结果只有三种：`lock-order`、`flaky`、空。`should_auto_rerun()` 只认 `flaky`。

## 验收

**改之前先测现状**：用第 79 件第一遍的真实日志（`/tmp/an79_full.log`，唯一失败是死锁）喂给 `failure_triage`，现状报「命中：Connection refused / 网关首个请求被断」，与失败原因无关；`should_auto_rerun` 在那个现场返回 0（要重跑）。

**改之后**：同一份日志只报「顺序敏感」一类并指出是锁，`should_auto_rerun` 返回 1（不重跑）。

**反向验证**：
- 把判据 A 的锁指纹去掉一个（`Deadlock found`）→ 同一份日志重新变成「抖动」结论，selftest 第 6 条应红。
- 把判据 C 的容错标记去掉 → 只有容错行的 refused 也会被判成抖动，selftest 第 9 条应红。

**selftest** 从 5 条扩到 10 条：原有五条（端口 refused / 建表失败 / 干净日志 / 编译错误 / 三类同现且有序）+ 新增五条（死锁夹着连接噪音只报锁 / 死锁单现报顺序敏感 / `Connection reset` 报自己的名字 / refused 全在容错行不报 / 有一条不在容错行仍报）。

## 不做

- **不按测试类名判**。类名会改名会拆分，症状跨仓库成立。
- **不解析 surefire XML 去切「失败行 ± N 行」的窗口**。日志是交错的，N 取多少都是猜；按指纹分类虽然粗，但可解释、可自测。
- **不在这件里修那个死锁**。本件只管「诊断别把锁说成抖动」；死锁本身是测试隔离还是 `PointDeductService.apply` 的加锁顺序（`point_flow` 唯一键 → 批次 → `point_tbl` 行），另立一件。
- **不把结论升级成「一定是环境」**。诊断仍然只是提示，退出码不变——失败就是失败。
- **不动 CI**。CI 上 `PREFLIGHT_CONCURRENT` 是 0，本来就不自动重跑，这条判据只在本地生效。

