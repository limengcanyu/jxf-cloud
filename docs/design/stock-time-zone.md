# 库存侧时间口径：把时区从隐式输入变成常量

## 1. 目标

同一份代码，在任何 JVM 时区下跑，落库的 `created_at` 字面量和归档窗口边界都必须完全一样。

为什么这件事现在值得做：CI runner 是 UTC，开发机是 UTC+8。同一段代码在两个地方行为不同，而 `stock` 的 159 条测试只在 UTC+8 下跑过——UTC 下的行为没有任何一条用例钉住。这不是「可能有问题」，是「已经在两个环境里跑出两种结果，只是没人看」。

## 2. 现状：两套口径混在同一个 `DATETIME` 列里

`docs/sql/stock.sql` 里 4 张表（`stock_tbl` / `stock_deduct` / `stock_ledger` / `stock_adjust`）的时间列都是 `DATETIME(3)`——**无时区**，存什么字面量就显示什么。

写入侧（3 处）：

- `StockServiceImpl` 4 处、`StockInboundWriter` 1 处，都是 `LocalDateTime.now(ZoneId.of("Asia/Shanghai"))`。写的是**北京墙钟**，与 JVM 时区无关。两个类各自声明了一份 `ZONE` 常量。

归档侧（6 处）：

- 3 个 scheduler 用 `Instant.now().minus(retention)` 算 cutoff；
- 3 个 archiver 把 cutoff 用 `Timestamp.from(cutoff)` 绑到 SQL 参数上。

`Timestamp` 是带瞬时的类型，Connector/J 写进 `DATETIME` 时**按 JVM 默认时区**折算成字面量。也就是说：写入口径固定北京时间，归档口径跟着 JVM 时区走。

读取侧没有这个问题：全仓 `stock` 模块没有一处 `getTimestamp`，都是 `getObject("created_at", LocalDateTime.class)`——直接拿字面量，不经时区换算。

另有一处小的：`StockSchemaCheck` 的 `checkedAt` 用 `LocalDateTime.now()`（JVM 时区），UTC 下会比库里的行「早 8 小时」，纯展示字段，但同一份报告里两个时间不同源。

## 3. 实测：UTC 下偏 8 小时，方向随部署地变

`mysql:8.4` 容器（系统时区 UTC）+ `mysql-connector-j` 9.7.0，同一时刻写四列：

| JVM 时区 | `LocalDateTime.now(上海)` | `Timestamp.from(Instant)` | `LocalDateTime.ofInstant(i, 上海)` |
| --- | --- | --- | --- |
| Asia/Shanghai | 10:42:23.576 | 10:42:23.570 | 10:42:23.570 |
| UTC | 10:42:25.412 | **02:42:25.404** | 10:42:25.404 |

结论三条：

1. UTC 下归档 cutoff 的字面量比行数据**早 8 小时**，`created_at < cutoff` 实际保留 **180 天 8 小时**——多留，安全侧；
2. 换成 UTC+9（东京）这类部署，方向反过来：窗口比配置**少 1 小时**，删得比说的早；
3. 读回不受影响——UTC JVM 下 `getTimestamp().toLocalDateTime()` 也回 `10:42`（Connector/J 的 `preserveInstants` 会让读回做对称换算）。**问题只在写参数这一侧**，所以不用动读取。

第 2 条是这条缺陷真正的样子：偏移方向由「机器在哪个时区」决定，而不是由代码或配置决定。多留 8 小时不痛不痒，少留的那一小时也没人会发现——直到某天审计问「180 天前的凭据怎么没了」。

## 4. 口径选择：固定 Asia/Shanghai，不切 UTC

四个理由，按权重排：

1. **库里现有数据全是北京墙钟**，`docs/sql/stock.sql` 的期初语句也按此写。切 UTC 要迁移 4 张表的历史数据，收益为零、风险全在迁移脚本上。
2. `DATETIME` 无时区，切 UTC 之后运维 `SELECT` 出来的时间与告警时间、日志时间差 8 小时，值班第一反应是「数据错了」。
3. 业务时区是确定事实（本项目部署在国内），不是可配置项——见第 6 节。
4. 关键：**时区常量与 CI 无关**。写入时的时区由代码决定，不由 runner 决定，这正是要修的东西。

## 5. 修法：把时区从隐式输入变成常量

### 5.1 新增 `StockTimes`

`services/athena-stock-service/src/main/java/com/spring/cloud/stock/service/StockTimes.java`（模块内，与 `SpringCloudStockServiceApplication` 同级；不往 `athena-common-*` 里塞——目前只有 stock 用得上，等第二个服务需要时再上移）：

```java
public final class StockTimes {
    /** 业务时区：库里 DATETIME 一律存这个时区的墙钟，不随 JVM 时区变化。 */
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    public static LocalDateTime now() { return LocalDateTime.now(ZONE); }

    public static LocalDateTime toLocal(Instant instant) { return LocalDateTime.ofInstant(instant, ZONE); }
}
```

### 5.2 三个 archiver 的参数从 `Instant` 改成 `LocalDateTime`

`StockDeductArchiver` / `StockAdjustArchiver` / `StockLedgerArchiver` 的 `archiveOnce(Instant cutoff)` → `archiveOnce(LocalDateTime cutoff)`，删掉 `Timestamp.from`，直接把 `LocalDateTime` 绑进 `?`。

**类型即口径**：参数是 `LocalDateTime` 之后，调用方拿不到「会被 JVM 时区解释」的入口，`Timestamp.from` 这种写法再也编不过。这比在方法体里做一次转换更硬——后者留着一个能传 `Instant` 的口子，下次照样有人踩。

### 5.3 三个 scheduler

`Instant.now().minus(retention)` → `StockTimes.now().minus(retention)`。

### 5.4 其余跟随

- `StockServiceImpl`、`StockInboundWriter` 删掉各自的 `ZONE` 常量与 `ZoneId` 导入，改用 `StockTimes.now()`；
- `StockSchemaCheck` 的 `LocalDateTime.now()` → `StockTimes.now()`。

改完的性质：全链路只有 `LocalDateTime`，`Instant` / `Timestamp` 不进任何 SQL 参数，JVM 时区对落库值的影响为零。

## 6. 为什么不加 `athena.stock.zone` 配置项

一旦可配，同一个库可能被两种时区写过：4 月部署配上海、5 月有人改了配置，`created_at` 在同一个列里混着两个时区，归档窗口、对账覆盖边界、报表全部失去参照——而且**混进去之后无法从数据里分辨**。

常量加一行注释，比一个「看着很灵活、错了查不出来」的配置项好。这条与「不追配置化」的一贯口径一致。

## 7. 明确不做

- **不改列类型**：`DATETIME` → `TIMESTAMP` 看似「让数据库管时区」，实际是把隐式转换搬进数据库（MySQL `TIMESTAMP` 按 `time_zone` 会话变量换算，还有 2038 上限），问题不但没消，还多了个会话级变量。
- **不迁移历史数据**：现有字面量本来就是北京时间，与新口径一致，没有要搬的东西。
- **不改读取侧**：已经全部 `getObject(..., LocalDateTime.class)`，正确。
- **不动其他服务**：`order` / `point` / `alert` 各有自己的时间口径，本件只收 `stock`，一次一个组件。
- **不加时区配置项**（第 6 节）。
- **不引入 `Clock` 注入**：`StockTimes.now()` 是静态方法，测试要固定时刻就直接调 `toLocal(固定 Instant)`，不需要为测试改生产签名。

## 8. 测试计划

### 8.1 新增 `StockTimesTest`（不起 Spring，纯单测）

1. `toLocalPinsShanghai`：`StockTimes.toLocal(Instant.parse("2026-12-25T02:42:00Z"))` 必须等于 `2026-12-25T10:42`。这条与 JVM 时区无关，任何实现只要算错时区就红。
2. `nowFollowsBusinessZone`：`StockTimes.now()` 与 `LocalDateTime.ofInstant(Instant.now(), 上海)` 相差小于 2 秒。把 `now()` 写成 `LocalDateTime.now()` 时，**在 UTC JVM 下差 8 小时必然红**，在本地上海不红——所以这条的正确用法是跟着 §8.3 的 UTC 回归一起看。
3. `zoneIsShanghai`：常量就是 `Asia/Shanghai`（防止有人为了「修 CI」把它改成 `systemDefault()`）。

### 8.2 三个 archiver 测试跟随改类型

调用点从 `Instant.now().minus(Duration.ofDays(N))` 改成 `StockTimes.now().minus(Duration.ofDays(N))`。既有语义用例（分批、单轮上限、末笔保留、对账点名行保护）一条不改。

另补一条**毫秒级边界**用例（放在 `StockLedgerArchiveTest`）：造两行，`created_at` 分别是 `cutoff - 1ms` 与 `cutoff`，断言只删前者。既有的窗口用例把数据造在 400 天前、cutoff 定在 180 天前，8 小时的偏移根本碰不到边界——这条补的就是「偏移会改变结果」的那个位置。

### 8.3 核心验收：UTC JVM 下跑一遍

```
mvn -o -pl :athena-stock-service test -DargLine=-Duser.timezone=UTC
```

要说清一件事：**改动前这条命令也是全绿的**。实测过：改动前在 UTC 下跑这三个归档类，`StockDeductArchiveTest` 12 条 + `StockAdjustArchiveTest` 12 条 + `StockLedgerArchiveTest` 14 条，**38 条一条没红**。三个归档测试的数据都造在窗口外很远（400 天 vs 180 天、400 天 vs 365 天、40 天 vs 30 天），8 小时偏移碰不到任何一条边界断言——这正是这个缺陷能活这么久的原因。

所以「UTC 下也绿」不是验收证据，**「UTC 下与上海下逐条一致，且新增的毫秒边界用例在两种时区下都绿」**才是。改动后两种时区下的结果必须逐条相同。

### 8.4 反向变异

- E1：`StockTimes.toLocal` 里 `ZONE` 换成 `ZoneOffset.UTC` → `toLocalPinsShanghai` 红；
- E2：`StockTimes.now()` 改成 `LocalDateTime.now()` → `nowFollowsBusinessZone` 在 UTC JVM 下红（本地上海不红，正好验证「必须靠时区回归」这个前提本身）；
- E3：`StockLedgerArchiver` 把 `LocalDateTime` 参数重新包成 `Timestamp.from(cutoff.atZone(ZONE).toInstant())` → 看起来是「按上海转换」，但 Connector/J 会再按 JVM 时区折一次，UTC 下字面量偏 8 小时，§8.2 的毫秒边界用例红。

E3 是最值得做的一条：它证明「类型即口径」不是洁癖——只要参数允许变回 `Timestamp`，就一定会有人在中间多转一次，而且转得看起来完全正确。

## 9. 验收

1. 上海时区：`athena-stock-service` 全模块测试全绿（159 + 新增 4 条：`StockTimesTest` 3 条、毫秒边界 1 条）；
2. UTC 时区：同一条命令 `-DargLine=-Duser.timezone=UTC` 全绿，且与第 1 条逐条一致；
3. 全仓 `mvn -o verify` 全绿；`spotless:check`、`python3 scripts/check_doc_numbers.py --root .` 通过；
4. CI（本身就是 UTC）绿——它是第三条独立证据，不是重复。

## 10. 实测结果（2026-12-25）

### 10.1 两种时区逐条一致

| 时区 | `athena-stock-service` | 说明 |
| --- | --- | --- |
| Asia/Shanghai | 163 条，`Failures: 0, Errors: 0` | 159 + `StockTimesTest` 3 + 毫秒边界 1 |
| UTC（`-DargLine=-Duser.timezone=UTC`） | 163 条，`Failures: 0, Errors: 0` | 与上海**逐条相同** |

不只是总数相同：两个日志按「测试类 + 条数」逐行 `diff`，21 个类的条数完全一致（`diff` 无输出）。改动前同样的命令在 UTC 下也是 38 条全绿，所以这条对比的价值不在「绿」，在「两边长得一模一样」。

### 10.2 三条反向变异全部被杀

| 变异 | 改法 | 实际结果 |
| --- | --- | --- |
| E1 | `StockTimes.toLocal` 的 `ZONE` → `ZoneOffset.UTC` | 上海下红 2 条：`toLocalPinsShanghai`（`expected: <2026-12-25T10:42> but was: <2026-12-25T02:42>`）、`nowFollowsBusinessZone`（`实际差 PT8H0.013434S`——`now()` 与 `toLocal()` 用了两个时区，这条用例顺手把它抓了出来） |
| E2 | `StockTimes.now()` → `LocalDateTime.now()` | **UTC 下红 1 条**（`PT7H59M59.977366S`），同一改动在**上海下 3 条全绿**——正好证明「这类缺陷只能靠时区回归抓」 |
| E3 | `StockLedgerArchiver` 把参数重新包成 `Timestamp.from(cutoff.atZone(ZONE).toInstant())` | UTC 下毫秒边界用例红：`只有真的早于 cutoff 的两行该删 ==> expected: <2> but was: <0>`（cutoff 字面量被折早 8 小时，一行都没删） |

E2 的对照组是这次最值得留的证据：它说明「本地跑绿」在这个问题上没有证明力，测试计划里那条 UTC 回归不是走形式。

E3 也照预期打中了：`atZone(上海).toInstant()` 看起来完全正确——它确实把 `LocalDateTime` 正确地转成了瞬时——但 `Timestamp` 一进 JDBC 就又被按 JVM 时区折了第二次。**只在参数类型上留一个 `Instant`/`Timestamp` 的口子，就一定会有人这样写。**

