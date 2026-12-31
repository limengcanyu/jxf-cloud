# 一个服务有四个名字，改一处另外三处不报错

## 名字写了四处

一个服务在本仓的「名字」不是一处事实，而是四处：

| 写在哪 | 谁在用 |
| --- | --- |
| 各模块 `application.yml` 的 `spring.application.name`（`spring-cloud-order-service`） | 注册中心里的名字；gateway 的 `uri: lb://spring-cloud-order-service` 按它找实例 |
| `application` 指标标签（`order-service`） | 第 89 件加的 `AthenaMetricsAutoConfiguration` 把上面那个名字**去掉 `spring-cloud-` 前缀**当标签值；告警规则 `sum by (application)`、Alertmanager 的 `group_by`、通知模板都按它分组 |
| `prometheus.yml` 的 `job_name`（`order-service`） | Prometheus 给每条抓到的序列打上 `job` 标签；规则里 `job="order-service"` 这种过滤用的就是它 |
| 规则 / 看板 / `*.test.yml` 里的字面值 | `job="…"` 是过滤条件，`application="…"` 是用例造的假数据、也是断言里期望的标签值 |

四处是同一个词，但没有任何一处从另一处生成。

## 改一处，另外几处都不报错

- **改名或改前缀**：`application` 标签跟着变，`job_name` 不变。看板按 `job` 筛还有数、告警按 `application` 分组落到另一个词上——值班看到的「服务」和看板里的「服务」不是同一个词，两张图各说各话，谁也不报错。
- **`job_name` 拼错**（`order_service`）：规则里 `job="order-service"` 的过滤永远空。告警永不触发，而 promtool 用例里写的就是同样的拼错名字（或者根本不筛 job），用例照样绿。
- **job 的 target 端口写错**：抓取直接失败，只有 target 是 down。规则语法、挂载、`[prometheus]` 读数、告警链路全都正常。
- **用例里写全名**：第 89 件之后真机标签是 `order-service`，而 `deploy/monitoring/prometheus/tests/http-5xx.test.yml` 里造的系列是 `application="spring-cloud-order-service"`——一个真机不会出现的值。规则现在只 `sum by (application)`、不筛值，所以照样绿；哪天有人给规则加 `application=…` 过滤，用例会用这个假值证明「规则能触发」，那是假绿。

最后一条是本件真实存在的：**用例里 6 处全名**（5 处 `input_series` + 1 处 `exp_labels`）。前三处当时全对，属于「缺口为零但要守住」。

## 修法

1. 用例里的 `application` 假值改成与真机一致的去前缀值：`order-service` / `user-service` / `point-service`。改完用 compose 里那个镜像实跑 `promtool test rules` 全部 9 份——34 段仍全 SUCCESS（规则本来就不筛这个值，改动是让假数据贴近真机）。
2. 新增 `scripts/check_service_names.py`，把四处钉在一起。

## 门禁判据

1. **硬**：`AthenaMetricsAutoConfiguration` 里读得到 `SERVICE_NAME_PREFIX`。它是「真机标签长什么样」的唯一依据；门禁用**实现里那个常量**去剥名字，而不是自己硬编码一份，这样改前缀的人不会绕过判据。
2. **硬**：`prometheus.yml` 每个 `job_name` 必须是某个模块 `spring.application.name` 去前缀后的值。
3. **硬**：每个 job 的 target 端口必须是那个模块自己的 `server.port`（端口写错 = 抓取失败，而其余检查全绿）。
4. **硬**：规则 / 看板里每一处 `job="X"` 的 X 必须是某个 `job_name`。
5. **硬**：规则 / 看板 / `*.test.yml` 里每一处 `application="X"` 的 X 必须是去前缀后的服务名之一。

读数：

```
[service-names] 服务名 12 个（去 spring-cloud- 前缀）、prometheus 7 个 job、
规则/看板里 job 过滤 22 处、application 字面值 5 处；报出 0 条
```

12 个名字里含 `examples` 下三个 demo 服务与 `athena-api-docs`（不带前缀，去前缀就是它自己）——判据 2 是「job → 名字」单向，没有 job 的名字不报。

## 反向验证

| 改成什么 | 门禁报什么 |
| --- | --- |
| `prometheus.yml` 的 `job_name: order-service` → `order_service` | 报 `job_name「order_service」不是任何模块…去掉前缀后的名字`，外加 22 处里所有 `job="order-service"` 逐行报「这条过滤永远空」 |
| order-service 的 `server.port` 8011 → 8012 | 精确 1 条：`job「order-service」抓 8011，而 …application.yml 的 server.port 是 8012` |
| 用例 `application` 改回 `spring-cloud-order-service` | 精确 1 条点名文件与行号 |
| 删掉 `SERVICE_NAME_PREFIX` | 1 条：读不到前缀，无从核对 |

自测 8 种：全对上、job 名拼错、端口不符、规则里 job 过滤不存在、用例写全名、用例写短名、读不到前缀常量、服务名不带前缀（`athena-api-docs` 那种）。

## 明确不做

- **不查 gateway 的 `lb://`**：它和 `spring.application.name` 同源，改一边另一边立刻 503，运行期就炸，不需要静态管。
- **不要求每个服务都被抓**：`admin-server`、`api-docs` 没依赖监控组件，本来就不该有 job。
- **不做正则求值**：`application=~"…"` 这类表达式不求值，只看等值字面量。
- **不查 `job` 标签是否真的在序列里**：那是 Prometheus 自己的事。
