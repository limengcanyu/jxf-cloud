# 告警按 application 分组，可没有一条指标带它

## 一处名字，四处使用

`application` 这个 label 在监控资产里被写死了四次：

| 位置 | 写法 | 期望 |
| --- | --- | --- |
| `deploy/monitoring/prometheus/rules/athena-runtime.yml` | `sum by (application) (rate(http_server_requests_seconds_count[5m]))` | 按服务算 5xx 比例 |
| `deploy/monitoring/alertmanager/alertmanager.yml` | `group_by: [alertname, application]` | 同一告警同一服务合成一条 |
| 同上 | `inhibit_rules[].equal: [application]` | 同一服务的 5xx 告警抑制同服务的下游失败告警 |
| `deploy/monitoring/alertmanager/templates/athena.tmpl` | `{{ if .CommonLabels.application }}@{{ .CommonLabels.application }}{{ end }}` | 通知里带上服务名 |

代码里一次都没注册过这个 label。`http_server_requests_*` 由 Micrometer 的 Observation 生成，
只带 `method` / `uri` / `status` / `outcome` / `exception`——`spring.application.name` 不是指标标签，
它是配置键。

## 这四处都不会报错

这才是它藏了这么久的原因。`by (application)` 里写一个没人注册的 label，PromQL 不报错：分组键里没有它，
结果就是「不按它分组」，一条 series 混着所有服务。`inhibit_rules` 的 `equal` 在两侧都没有这个 label 时
视为相等，于是抑制范围从「同一服务」扩大成「全机器」——`order-service` 的 5xx 高，会压制
`stock-service` 的下游失败告警。模板里的 `if` 是守卫，没有 label 就静默不渲染，通知看起来完全正常。

四件事全部「绿着」，只是都不是本来想表达的意思。

## 仓库里其实有人局部修过

盘查时发现四处 `management.metrics.tags.application`：

- `monitor/athena-alert-service`：`${spring.application.name}`
- `monitor/athena-admin-server`：同上（但这个服务不引 monitoring 组件、没有
  `micrometer-registry-prometheus`、不在 prometheus 的 7 个 target 里，这行配置不会出现在任何被
  抓取的地方）
- `platform/athena-gateway`：同上
- `platform/athena-eureka-server`（`application-eureka-server.yml`）：同上

四处都是同一个局部修法，覆盖 4/9 个服务；另外 5 个服务的指标裸着，一条 `application` 都没有。
而且值带 `spring-cloud-` 前缀：`spring.application.name` 是 `spring-cloud-order-service`，
prometheus 的 `job_name` 却是 `order-service`，规则里 6 处过滤写的是 `job="order-service"`。
同一份「服务叫什么」在两套命名里各说一遍。

## 修法：一处注入，值与 job 同名

`components/athena-component-monitoring` 原来只有一个 `pom.xml`（把 actuator 与 prometheus registry
捆在一起）。这一件给它加上自动装配：

```text
AthenaMetricsAutoConfiguration
  └─ MeterRegistryCustomizer<MeterRegistry>
       registry.config().commonTags("application", 去前缀的 spring.application.name)
```

- 值去掉 `spring-cloud-` 前缀，`spring-cloud-gateway` → `gateway`、`spring-cloud-eureka-server` →
  `eureka-server`，与 `prometheus.yml` 的 `job_name` 同词。值班在通知里看到的「服务」和看板里的 job
  是同一个词，不用做心算。
- 拿不到 `spring.application.name` 时兜底成 `athena-unknown`，宁可显示一个显眼的假名字，
  也不要静默变成空标签——空标签会让抑制又退化成「全机器」。
- 四处 `management.metrics.tags.application` 全部删掉，换成一段注释指向组件。留着的话会出现两个同名
  commonTag，谁最后应用谁赢，值可能是带前缀的那一版——比不配更难查。

## 门禁：每个分组用的 label 都要找得到来源

`scripts/check_alert_label_sources.py`：

1. 从告警规则与看板的 `by (...)` / `without (...)`、Alertmanager 的 `group_by` 与
   `inhibit_rules.equal` 里收集「按什么 label 分组」；
2. 从三处找来源——源码里的 tag 注册（`.tag("x", …)`、`.tags(…)`、`commonTags(…)`、`Tags.of(…)`
   里成对 key 的偶数位是纯字符串字面量）、配置里的 `management.metrics.tags.<x>`、
   框架内置集合；
3. 找不到就是「按一个不存在的 label 分组」，报错；豁免写进 `deploy/monitoring/label-waivers.txt`，
   双向校验（豁免过期也报）。

内置集合只收能说清出处的：`alertname`（Prometheus 每条告警自动带）、`le` / `quantile`
（Histogram / Summary）、`__name__`、`uri` / `outcome` / `method` / `exception`（micrometer 的
`http_server_requests`）。不为消红往里塞东西——塞进去等于把这一类问题的出口打开。

读数是 `[alert-labels] 分组/抑制用了 46 处、13 个 label；源码注册 16 个、内置 8 个、豁免 0 个；报出 0 条`。

### 一个差点让门禁白开的坑

第一版 `yml_tag_keys` 扫的是「任意 `tags:` 下面的键」。`athena-alert-service` 的 `application.yml` 里
有个 `notify.tags.application`（告警通知的标签），于是 `application` 永远「有来源」，反向验证时把
注入点改名了它还是绿的。改成只认 `metrics.tags` 这一条路径（用缩进栈记祖先链）才收口。

顺带这一版还逼出了另外三处 `metrics.tags.application`（admin / gateway / eureka）——
门禁写对了，问题自己排队出来。

## 反向验证

- 把 `commonTags("application", …)` 改名成 `commonTags("app", …)`：报 **17 条**，逐条点名
  `athena-runtime.yml:13/15/18`、看板 13 处、`alertmanager.yml:10/26`；改回 0 条。
- 把 `inhibit_rules` 的 `equal: [application]` 改成 `equal: [tenant]`：报 1 条
  「`alertmanager.yml:26` 按 tenant 分组/聚合/抑制，但源码与配置里都没有注册过这个 label」。
- 自测 6 种：有来源全绿 / 规则按不存在的 label 聚合 / Alertmanager 按不存在的 label 抑制 /
  内置 label（`alertname`、`le`）放行 / 豁免放行 / 豁免过期。
- 组件单测 7 条：名字换算三个分支、customizer 装配、`SimpleMeterRegistry` 上真挂上 tag、
  `PrometheusMeterRegistry.scrape()` 文本里出现 `application="point-service"`、
  `AutoConfiguration.imports` 里登记了本类。

## 明确不做

- **不改 `job_name`**：`job` 在 dashboard 变量、规则过滤、看板的 `job=~"$job"` 里用了很多次，
  改名会让这层全部重来，而 `application` 只在这一件的四处使用。让标签值向 job 靠，比让 job 向
  配置靠便宜。
- **不给 api-docs / admin-server 加指标**：它们不引 monitoring 组件是有意的（不暴露
  `/actuator/prometheus`），prometheus 也不抓它们。给它们配 `metrics.tags` 属于给一个没人抓的
  registry 打标签。
- **不动 Alertmanager 的路由与抑制规则本身**：`equal: [application]` 的语义在标签真的存在之后就是对的，
  这一件只补产生者。
- **不校验 `group_by` 里 label 的取值**：取值来自指标，随服务增减变化，静态比对只会天天红。
