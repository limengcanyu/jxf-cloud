# 消费停摆检测（athena-component-reliable-message-kafka）

## 1. 问题

第 11 节已经给消费侧打了三个点：处理成功、重复、失败，另外还有耗时。它们回答的是「处理得对不对、快不快」，回答不了「**还有多少条没处理**」。

于是三类故障在监控上完全看不见：

1. **消费停摆**：消费线程死掉、`@KafkaListener` 容器没起来、实例启动时配置写错导致不订阅。表现是 offset 一直不动，但 `processed` 计数器只是「不涨」——没有流量的时候它也不涨，两者无法区分。
2. **持续落后**：下游变慢，消息堆在 broker 上。`AthenaConsumerSlow` 只在「已经消费的那条」上量测，lag 堆到一万也照样可能不报警。
3. **分区倾斜**：某个分区被卡住，其他分区正常滚动，按 consumer 维度的平均值把问题稀释掉。

判断这几种情况需要的唯一指标是 **lag = 分区最新 offset − 消费组已提交 offset**。

## 2. 不用 kafka_exporter

最初的方案是接 `kafka_exporter`。放弃它的原因：

- 多一个进程、一套 Deployment/PodMonitor 清单、一个 scrape job，还要在它自己那儿再配一遍组名与 topic——配置两处容易不一致；
- 应用里本来就有 `kafka-clients` 的 `AdminClient`（`spring-kafka` 带进来的），组名（`spring.kafka.consumer.group-id`）和 topic 都是已知的，查一次 offset 是两三行代码。

代价是每个开启采集的进程多一个到 broker 的短连接和每 30 秒一次的管理请求，与省掉一整套部署比可以接受。**默认关闭**，在 k8s 里按需打开。

## 3. 采集口径

| 场景 | 处理 |
| --- | --- |
| 已提交 offset 缺失（新组、`auto.offset.reset` 之前） | 以 `earliest` 兜底，lag = `latest − earliest`，即「全量待消费」；新组按 `members` 的订阅 topic 反推分区，否则它会完全不可见 |
| 已提交 offset 大于 `latest`（offset 回退、topic 重建） | lag 记 0，不报负数 |
| 分区被删除、查询中途报错 | 该次采集整体失败，`success` 置 0，不写半份数据 |
| `topic-prefixes` 非空 | 只看这些前缀的 topic，用于一个进程只管一部分 topic 的场景 |
| 采集失败 | 旧的行保留、`success=0`，告警规则要求 `success==1`，宁可「数据过期」也不让过期数据冒充新数据 |

## 4. 指标

| 指标 | 类型 | 标签 | 说明 |
| --- | --- | --- | --- |
| `athena.kafka.consumer.lag` | Gauge（`MultiGauge` 多行） | `group`、`topic`、`partition` | 每分区一行，聚合交给 PromQL 的 `sum by` |
| `athena.kafka.consumer.members` | Gauge | `group` | 组内成员数，停摆判定的另一半 |
| `athena.kafka.consumer.collect.success` | Gauge | — | 1 = 最近一次采集成功，0 = 失败 |
| `athena.kafka.consumer.collect.errors` | Counter | — | 采集失败次数，查问题时看趋势 |

分区级而不是 topic 级：倾钭只有下钻到分区才看得见，而 topic 级只是 `sum by (topic)` 的事。

## 5. 告警规则

新增 `deploy/monitoring/prometheus/rules/athena-kafka-lag.yml`，与 `athena-consumer.yml` 分工：那份管「处理得对不对」，这份管「有没有在落后」。

| 告警 | 表达式 | 级别 | 判据 |
| --- | --- | --- | --- |
| `AthenaConsumerStalled` | 分组 lag > 0 **且** 该组成员数为 0，持续 10 分钟 | critical | 有活没人干，是真正的停摆；只加 `success==1` 避免采集失灵时误报 |
| `AthenaConsumerLagHigh` | 分组 lag > 5000，持续 15 分钟 | warning | 有人在消费但追不上，先看单条耗时与下游 |
| `AthenaConsumerLagCollectFailed` | `success == 0` 持续 10 分钟 | warning | 采不到数据本身就是故障，别让监控自己静默 |

`Stalled` 必须同时满足两个条件：只有 lag > 0 可能只是「消费慢」，只有 members = 0 可能只是「本来就没消息」。这两条的组合才是「消息堆着、没人消费」。

## 6. 装配与开关

前缀 `athena.reliable-message.kafka.lag`，默认 `enabled=false`：

| 配置 | 默认 | 说明 |
| --- | --- | --- |
| `enabled` | `false` | 打开才装配，本地开发不启 Kafka 也能起服务 |
| `interval` | `30s` | 采集间隔，必须明显大于 `default.api.timeout.ms`（10s） |
| `group-ids` | 空 | 空则取 `spring.kafka.consumer.group-id` |
| `topic-prefixes` | 空 | 空则不限 |
| `bootstrap-servers` | 空 | 空则取 `spring.kafka.bootstrap-servers` |

装配条件：`AdminClient` 在 classpath、`MeterRegistry` 在**容器里真的存在**、开关打开、能拿到至少一个 groupId；缺一个就不装配。

这里踩了一个坑，写下来免得以后再犯：`@ConditionalOnClass(MeterRegistry.class)` 只判断类在不在 classpath 上，判断不了 Bean 在不在。组件只依赖 `micrometer-core`，容器里没有 `MeterRegistry` 时，条件照样成立，然后注入失败把整个应用启动干掉——一个监控特性不该有这种副作用。改成 `@ConditionalOnBean(MeterRegistry.class)` 之后还要加 `@AutoConfiguration(afterName = {...MetricsAutoConfiguration, SimpleMetricsExportAutoConfiguration})`，否则本自动配置可能先于指标自动配置被处理，`@ConditionalOnBean` 看不到那个还没注册的 Bean，结果同样是「明明有 registry 却不装配」。

服务里开启的方式（以 point-service 为例）：

```yaml
athena:
  reliable-message:
    kafka:
      lag:
        enabled: true
        group-ids: [spring-cloud-point-service]
        interval: 30s
```

k8s 清单里这一行是**注释掉的**：仓库的部署清单不包含 Kafka，没有 broker 的集群打开它只会每 30s 刷 `collect.errors` 并触发 `AthenaConsumerLagCollectFailed`。接了 Kafka 再在 `athena-point` / `athena-alert` 的容器 env 里加 `ATHENA_RELIABLE_MESSAGE_KAFKA_LAG_ENABLED=true`。

没有可观测的消费组时监控器只打一条 warn 不启动调度——配错了能在启动日志里看见，但不影响服务。

生命周期沿用 `SmartLifecycle`：`start()` 创建 `AdminClient` 与单线程调度器，`stop()` 先停调度再关客户端；采集异常只记日志与指标，不抛到调度线程外面。

## 7. 不做的事

- 不做自动扩缩容 / 自动重置 offset（错位比 lag 更危险，必须人工确认）；
- 不做 lag 趋势预测、不做「预计追平时间」；
- 不替代第 11 节的消费结果指标：那三条讲业务正确性，这条讲进度；
- 不采集 broker 侧指标（磁盘、ISR、under-replicated partition 属于 kafka_exporter 的活，需要时再单独接）。

## 8. 验收

```bash
# 纯计算 + 采集失败 + 指标发布
./scripts/verify.sh -m athena-component-reliable-message-kafka

# 告警语法
promtool check rules deploy/monitoring/prometheus/rules/*.yml

# 真集群里看指标
curl -s localhost:8085/actuator/prometheus | grep athena_kafka_consumer
```

集成用例用 `apache/kafka:3.9.1` 容器：造 3 条消息不消费，采集后断言 `lag=3`；再手工提交 offset 到 3，断言 `lag=0`。