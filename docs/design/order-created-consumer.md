# order.created 消费侧接入（alert-service）

## 1. 目标

`order.created` 目前只有生产方（order-service 第 9 节）。这一节给它接第一个消费者，同时把「新服务怎么用 `ReliableKafkaListener`」固化成一份可复制的范式。

选 alert-service 而不是积分服务的理由：

- **不碰账务语义**。积分漏一条是账不平，通知漏一条只是少了一条提醒，失败代价不对称，适合先验证模板。
- **它本来就是「消息汇聚点」**。现在收 Grafana webhook，再收一条业务事件，职责一致。
- **消费侧要验证的是「去重 + 异常重投」，不是业务逻辑**。用一个只打印的通知消费者，失败时能一眼看出是模板问题还是业务问题。

## 2. alert-service 需要新增什么

它原本没有数据库（只收 webhook 打日志）。消费侧必须持久化去重键，否则重启后同一条消息会被再处理一次，所以这一节给它加上 MySQL——只用于 `athena_consumed_message`，不引入业务表。

这是本次唯一的「基础设施变化」，明确写在这里，避免以后有人以为是顺手加的。

## 3. 消费链路

```java
@KafkaListener(topics = "${alert.order-consumer.topic:order.created}",
               groupId = "${spring.kafka.consumer.group-id}")
public void onMessage(ConsumerRecord<String, String> record) {
    listener.onMessage(record, "order-created-notice", this::handle);
}
```

`ReliableKafkaListener` 内部顺序（桥接模块第 4 节已定）：

```
messageId = headers["athena-message-id"]（缺失回退 record.key()）
  ↓
INSERT 去重表（主键冲突即重复 → 直接返回，正常 ack）
  ↓
handle(topic, payload) → 解析 JSON、打印通知
  ↓
异常 → 撤销去重标记 → 抛出 → 交给 DefaultErrorHandler 重试
```

三个决定：

1. **consumer 标识 = `consumer-id:order-created-notice`**，`consumer-id` 取 `spring.application.name`（`spring-cloud-alert-service`）。换 group 不会抹掉去重历史，这是桥接模块第 4 节的既定语义。
2. **异常一律 rethrow**。Kafka 的 offset 在监听器正常返回后才提交；吞异常等于消息算消费了、通知没发，去重表还记了一笔，永远补不上。
3. **不配 DLT**。重试 3 次仍失败的先记 ERROR 日志丢弃。通知类消息的价值随事件新鲜度衰减，进 DLT 也没人回放；等真需要补偿再做。

## 4. 只消费不发消息的服务要关掉投递器

`ReliableMessageAutoConfiguration` 会无条件装配 `OutboxDispatchScheduler`：alert-service 只消费，却每 5 秒去扫一次空的 outbox 表。为此新增开关：

| 配置 | 默认 | 说明 |
| --- | --- | --- |
| `athena.reliable-message.dispatch-enabled` | `true` | 置 false 时只装配发送能力之外的消费链路，不起投递定时器 |

alert-service 显式设为 `false`。关掉后 `OutboxStore`、`OutboxDispatcher` 仍在（`OutboxMessagePublisher` 依赖 store），只是没有定时器空转——不额外拆装配，避免一个开关控制两套语义。

## 5. 配置

```yaml
spring:
  kafka:
    bootstrap-servers: ${KAFKA_BOOTSTRAP_SERVERS:localhost:9092}
    consumer:
      group-id: spring-cloud-alert-service
      auto-offset-reset: earliest      # 首次上线不漏已有事件；topic 建好后按 group 记录位点
      key-deserializer: org.apache.kafka.common.serialization.StringDeserializer
      value-deserializer: org.apache.kafka.common.serialization.StringDeserializer
  datasource:
    url: jdbc:mysql://${DB_HOST:localhost}:${DB_PORT:3306}/alert?...
alert:
  order-consumer:
    topic: order.created
athena:
  reliable-message:
    dispatch-enabled: false
```

`auto-offset-reset: earliest` 是有意的：新 group 第一次订阅时，`latest` 会跳过 topic 里已有的事件，通知就丢了；用 `earliest` 最多重复一条（去重表会挡）。

数据库需要执行 `docs/sql/reliable-message.sql` 里的 `athena_consumed_message`。

## 6. 错误处理

显式声明 `DefaultErrorHandler`：`FixedBackOff(1s, 3)`，即间隔 1 秒重试 3 次，之后记日志跳过。不声明的话 Spring Kafka 的默认值是 9 次、间隔 1 秒且无上限间隔，通知类消息不值得重试这么久。

## 7. 测试与验收

| 测试类 | 覆盖点 |
| --- | --- |
| `OrderCreatedConsumerTest` | 单元：合法 JSON 能解析出 orderId/userId 并计入处理数；非法 JSON 抛异常（必须 rethrow 才能重试，不能吞） |
| `OrderCreatedConsumerIntegrationTest` | 真实 Kafka + 真实 MySQL：用 `KafkaTemplate` 发一条带 `athena-message-id` 头的 `order.created` → 消费者处理一次、去重表恰好一行；再发同一条 → 处理数不涨；`dispatch-enabled=false` 时容器里没有 `OutboxDispatchScheduler` |

验收标准：

1. 消息只处理一次，重复消息被去重表挡下（集成测试断言处理计数不增长）。
2. 关闭投递开关后上下文里没有 `OutboxDispatchScheduler`，其它消费链路照常工作。
3. 全量 `mvn -B -Pexamples,extensions clean install` 通过。

## 8. 不做的事

- 不做邮件/短信/webhook 的真正发送：这一节验证的是消费模板，通知先落日志；接发送是另一个组件（要处理渠道失败、模板、限流）。
- 不做 DLT：见第 3 节第 3 点。
- 不改积分链路：这一件只做通知消费。积分入账已在消费模板跑稳后单独做完，见 [point-credit-consumer.md](point-credit-consumer.md)。
- 不给 alert-service 加 outbox 业务表：它不生产事件。
