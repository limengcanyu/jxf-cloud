# 指标声明对账：从发布一条线开到全部

## 为什么做

第 55 件就写下了「代码注册的指标 ↔ 看板查询 ↔ 告警规则」这道门禁，但只让它查 `athena.release.*` 一条线。
理由写在脚本头里，也是真的：全仓扫 `athena.*` 会把 `@ConfigurationProperties(prefix = "athena.xxx")`
这类**属性前缀**当成指标，报出一堆假红。

问题是那个理由限制的其实是**扫描方式**，不是范围。剩下的代价是：仓库里 70 个指标声明，只有 7 个
被这道门看着，另外 63 个谁改名字都没人拦。而这一类改名的后果恰好最坏——

- 看板里写错的指标，面板**静默空白**，不报错、不告警；
- 告警规则里写错的指标，规则**永远不触发**，等于这条告警从来没存在过；
- promtool 测试里写错的指标，样本造不出来，但测试照样绿着——它验的是「规则表达式在给定样本下会不会
  firing」，样本是测试自己造的，跟真实指标名对不对毫无关系。

第 72 件做完之后，k8s 那条线的静态判据已经相当密了。这一件换方向，把监控这条线补齐。

## 在哪跑

`scripts/verify.sh` 的 `check_runbook` 段（与第 55 件同一个位置），CI 里是 `Check metrics consistency`
步骤。没有新增门禁步骤——这次是同一道门禁换扫法，不是加第二道。

## 落地了什么

1. `scripts/check_metrics_consistency.py` 重写：声明点三种形态、后缀循环归一、YAML 解析规则与
   promtool 测试、范围开到全部 `athena` 指标，自测 3 种 → 12 种。
2. `deploy/monitoring/metric-waivers.txt` 新增（现在为空）：确实要引用一个不由本仓声明的指标时的
   登记处，双向校验。
3. `docs/design/metric-declaration-reconciliation.md` 就是本文。

读数（2026-12-28 实测）：

| 项 | 数 |
| --- | --- |
| 代码里声明的指标 | 70 |
| 被看板 / 规则 / 测试引用 | 46 |
| 声明了但没被引用（只报读数） | 24 |
| 被扫的查询表达式 | 99 |
| 引用了但没声明（硬判据） | 0 |
| 豁免 | 0 |

## 判据

1. **硬：表达式里出现的每个指标必须有声明。** 看板 `targets[].expr`、告警规则 `expr`、promtool 测试
   `expr` 三处都扫；取出的 `athena_*` 名字剥掉 Prometheus 后缀后，必须能在 `src/main` 的 Java 里找到
   声明点。找不到就红，并指出是哪个面板 / 哪条告警。
2. **硬（只对 `athena.release.*`）：声明了就必须有看板。** 第 55 件那两条判据原样保留——发布指标
   每条都必须有看板面板，且不能只出现在告警里。这条线是发布流程的判据，不允许「采了留着看」。
3. **豁免双向。** `metric-waivers.txt` 一行「指标名 原因」；豁免的那个名字再没被任何表达式引用过时，
   报「豁免过期」，要求删行。

其余业务指标「声明了但没被引用」只进读数，不红。为什么区别对待：`athena.point.adjust`、
`athena.stock.adjust.rows` 这些是给排障时临时查的数，采着不亏；而 `athena.release.*` 是发布判断的
依据，没有看板就等于没有这条判断。这个区别是有意的，不是遗漏。

## 实现要点

四个坑，每一个都会让人写出看起来对、实际全是假红的脚本：

1. **声明形态不止一种。** 大部分指标名落在 `static final String NAME = "athena.xxx"` 常量里，一部分
   落在 `Gauge/Counter/Timer.builder("athena.xxx")` 上，而 `athena.alert.*` 全部是
   `registry.counter("athena.alert.event", "status", status)` 这种**直调**。只认 builder 的话，
   整个 alert 服务的 12 个指标一个都看不见。
2. **Prometheus 会给指标加后缀。** Counter 展开成 `_total`，Timer 展开成 `_seconds_count` /
   `_seconds_sum` / `_seconds_bucket`。所以 `athena.consumer.duration` 在规则里写作
   `athena_consumer_duration_seconds_count`。逐字比会得出「这个指标没声明」；只剥一次也不够——
   `_seconds_count` 剥掉 `_count` 还剩 `_seconds`，必须循环剥到不再变化。
3. **`expr: |` 是多行块。** 原来用 `re.findall(r"expr:\s*(.+)")` 只抓得到第一行的那个竖线，块里的
   PromQL 一行都没取到。`athena-kafka-lag.yml`、`athena-gateway-downstream.yml`、
   `athena-gateway-route-timeout.yml` 全是这个写法，等于整份规则在盲区里。改用 YAML 解析后，
   `expr` 字段由解析器展开，多行单行一视同仁。
4. **annotation 里的表名不是指标。** `athena-outbox-patrol.yml` 的 description 写着「先确认
   `athena_outbox_message` 的 idx_status_updated 还在」，全文扫会把它当成一个没声明的指标。
   只取 `expr` 字段，description / summary / 注释行都不参与对账。注释行里写的 `→ athena_xxx`
   同样不算——那是给人看的映射说明。

## 不做

- **不要求「声明了就必须被引用」。** 现在是 24 个没被引用，逐个补看板不是这个仓库当前该做的事；
  而且这个判据一开，任何人加一个新指标都得同时改看板，否则 CI 红——那会把「加指标」变成需要
  谈判的动作。
- **不管框架自带指标。** `http_server_requests_*`、`jvm_*`、`process_*`、`hikaricp_*` 不经过本仓
  声明，只认 `athena_` 前缀。
- **不校验指标的类型。** `athena.release.smoke.ok` 声明成 Gauge 还是 Counter，静态阶段看不出来；
  类型错了的表现是数值不符预期，得靠运行期验。
- **不校验 tag / label 名。** `{result="failed"}` 里的 `result` 是否真在代码里打过，需要解析
  Micrometer 的 tag 构造，代价远大于收益。
- **不替换 promtool。** 这道门禁只保证「名字存在」，规则算得对不对仍然靠
  `promtool test rules`（CI 里已有这一步）。

## 验收

- 自测 12 种：三种声明形态、Timer 后缀归一、多行 `expr` 块、description 里的表名不误判、拼错名字、
  promtool 测试里的表达式、release 线两条硬判据、非 release 线只报读数、豁免生效、豁免过期。
- 真实仓库四处反向验证（改坏 → 红且点名 → 复原 → 绿），每一处都同时跑第 55 件的旧脚本做对照：

| 改坏的位置 | 新脚本 | 旧脚本 |
| --- | --- | --- |
| `athena-kafka-lag.yml` 多行块里的 `athena_kafka_consumer_members` | 红，点名 | 绿（整份文件在盲区） |
| 看板里的 `athena_alert_event_total`（直调形态声明） | 红，点名 | 绿（直调形态看不见） |
| `athena-consumer.yml` 里的 `athena_consumer_duration_seconds_count` | 红，点名 | 绿（后缀没归一，只查 release 线） |

- 顺带验到一条：第一次反向验证把锚点选在了 `athena-consumer.yml` 顶部的注释行，改完**不红**——
  这正是想要的，注释里的指标名不参与对账。