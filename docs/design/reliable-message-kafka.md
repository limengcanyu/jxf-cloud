# 可靠消息 × Kafka 桥接设计

## 1. 背景与目标

`athena-component-reliable-message` 只负责「事务内落库 + 定时投递 + 消费去重」，`MessageSender` 是 SPI，默认实现只写日志。这意味着它可以直接上线，但也就没有一条真正把消息送到 MQ 的样例：接入方要自己摸索怎么把 outbox 的至少一次投递语义、失败重试、消费去重和 Kafka 的 ack 语义对上。

这一轮补上一个 Kafka 桥接模块，目标：

- 发送侧给出一个「投递成功 = broker 已确认」的 `MessageSender` 实现，让 outbox 的重试机制真正有意义。
- 消费侧给出一个「去重 → 业务处理 → 失败重投」的监听器模板，把 ack 时机与去重表的写入顺序讲清楚。
- 用真实 Kafka（Testcontainers）验证一整条链路，而不是拿 mock 顶替。

**非目标**：

- 不新建 topic、不管理分区与副本、不做 schema registry。
- 不实现 RocketMQ / RabbitMQ 版本，它们是同一形态的另一份实现，等有人用再说。
- 不改 core 的 `OutboxStore` / `OutboxDispatcher` / 表结构。

## 2. 为什么单独建模块

| 方案 | 问题 |
| --- | --- |
| 把 Kafka 实现塞进 `athena-component-reliable-message` | 违背「组件不绑定 MQ」的定位，所有引入可靠消息的服务都要被迫带上 `spring-kafka` |
| 复用现有 `extensions/athena-component-kafka` | 它是 demo：topic 写死成 `string-topic`、副本数写死 3、`@KafkaListener` 固定监听三个示例 topic、序列化用 `Object`、还依赖 `spring-boot-starter-web` 与 `spring-cloud-starter-stream-kafka`。往里加东西等于给 demo 续命 |
| 写在业务服务里 | 每个服务复制一遍，语义各自漂移 |

新建 `extensions/athena-component-reliable-message-kafka`，只依赖 `athena-component-reliable-message`（拿 `MessageSender` / `OutboxMessage` / `MessageDeduplicator`）和 `spring-kafka`，不带任何 web 依赖。

## 3. 发送侧：`KafkaMessageSender`

```java
public class KafkaMessageSender implements MessageSender {

    @Override
    public void send(OutboxMessage message) {
        // key 用 messageId：同一消息重投落到同一分区，也方便按 key 排查
        ProducerRecord<String, String> record = new ProducerRecord<>(message.topic(), message.messageId(), message.payload());
        record.headers().add(HEADER_MESSAGE_ID, message.messageId().getBytes(UTF_8));
        try {
            kafkaTemplate.send(record).get(sendTimeout.toMillis(), MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Kafka 发送被中断：" + message.messageId(), e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("Kafka 发送失败：" + message.messageId(), e.getCause() == null ? e : e.getCause());
        }
    }
}
```

三个关键点：

1. **必须阻塞等 ack**。现有 `SendMessageService` 用的是 `whenComplete` 异步回调，失败只记日志。拿到 outbox 场景里就是「消息丢了但 outbox 标了 SENT」。这里用 `.get(timeout)`，只有 broker 确认才返回，否则抛异常让 `OutboxDispatcher` 记 PENDING 并退避重试。
2. **key 用 messageId**。重投同一条消息会进同一分区，消费顺序稳定；同时避免默认轮询把同一条消息的重投打到不同分区。
3. **payload 保持 String**。和 `LoggingMessageSender` 一致，由调用方自行序列化，组件不替业务选 JSON 还是 Avro。

生产者配置建议（写在服务侧自己的 `application-kafka.yml` 里；模块不硬编码，也不提供样例文件，避免和业务的分区、压缩策略打架）：

| 配置 | 值 | 理由 |
| --- | --- | --- |
| `acks` | `all` | 至少要 leader + 全部 ISR 确认，否则 broker 挂了会丢 |
| `enable.idempotence` | `true` | 生产者重试导致的重复写入由 broker 侧去重，是免费保险 |
| `retries` | `Integer.MAX_VALUE`（幂等模式下有效） | 配合 outbox 的重试，交给 Kafka 客户端处理瞬时错误 |
| `max.in.flight.requests.per.connection` | `5`（幂等模式默认） | 与幂等配合，不会乱序 |

`send-timeout` 默认 5 秒，必须小于 outbox 的 `lock-timeout`（60s）：发送卡住超过 60 秒，`SENDING` 状态会被其它实例当成僵死任务回收，两条实例同时投递同一条消息。这个约束要写进配置注释。

## 4. 消费侧：`ReliableKafkaListener`

不自动注册监听器——topic 与并发度是业务决定的事。提供的是一个处理模板，业务侧自己写 `@KafkaListener`：

```java
@KafkaListener(topics = "point.increase", groupId = "order-service")
public void onMessage(ConsumerRecord<String, String> record) {
    listener.onMessage(record, "point-increase", (topic, payload) -> pointService.increase(payload));
}
```

业务侧只给一个 handler 名，`consumerId` 由配置（缺省 `spring.application.name`）补上，拼成 `order-service:point-increase`。

模板内部顺序：

```
messageId = headers["athena-message-id"]（缺失则回退 record.key()）
  ↓
deduplicator.tryConsume(consumer, messageId)
  ├─ false（已消费）→ 直接返回，正常 ack
  └─ true → handler.handle(topic, payload)
            ├─ 成功 → 返回，offset 提交
            └─ 失败 → deduplicator.remove(consumer, messageId) 后 rethrow
```

三个语义要点：

- **必须先写去重表再执行业务**，且去重表与业务表同库——这样业务事务回滚时去重标记一起消失（`ReliableMessageConsumer` 已有这个语义，这里只是复用）。
- **异常必须 rethrow**。Kafka 的 offset 在监听器正常返回后提交，吞掉异常等于「消息被消费了但业务没做」，且去重表里已经记了一笔，后续再也补不上。rethrow 后由 Kafka 的重试 / `DefaultErrorHandler` 接管。
- **consumer 标识用 `consumerId + ":" + handler 名`**，`consumerId` 取 `athena.reliable-message.kafka.consumer-id`，没配就回退 `spring.application.name`（再无则 `athena`）。最初设计写的是 `groupId + ":" + handler 名`，但 group 是监听器上的注解参数、模块拿不到，只能由业务显式传；退一步用服务名 + handler 名同样能保证「同一服务内多 listener 互不影响」，且换 group 不会改变去重键——真要区分不同消费方，配 `consumer-id` 即可。

topic 的 `DefaultErrorHandler` 与死信 topic 属于业务侧 Kafka 配置，本模块不代劳，但文档给出推荐：3 次重试后进 `topic.DLT`，DLT 由人工处理，与 outbox 的死信不是一回事（outbox 死信是「发不出去」，Kafka DLT 是「消费处理不了」）。

## 5. 配置项

前缀 `athena.reliable-message.kafka`：

| 配置 | 默认 | 说明 |
| --- | --- | --- |
| `enabled` | `true` | 关掉则不装配 sender / listener |
| `send-timeout` | `5s` | 等 broker ack 的上限，必须小于 `lock-timeout` |
| `consumer-id` | 空（回退 `spring.application.name`） | 去重键前缀，见第 4 节 |

装配分成两个自动配置类，原因是一个顺序陷阱：

- `ReliableMessageKafkaAutoConfiguration`（发送侧）：`before = ReliableMessageAutoConfiguration`，`afterName = org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration`。core 的默认 `LoggingMessageSender` 和 Kafka 发送器都用 `@ConditionalOnMissingBean(MessageSender.class)`，**谁先注册谁生效**；排在 core 后面就只能拿到日志投递器，消息永远发不出去。它同时要排在 Boot 的 Kafka 自动配置之后，否则判断 `KafkaTemplate` 是否存在时它还不在容器里。
- `ReliableMessageKafkaConsumerAutoConfiguration`（消费侧）：`after = ReliableMessageAutoConfiguration`，因为 `ReliableKafkaListener` 依赖 core 装配的 `ReliableMessageConsumer`。两者顺序要求相反，只能拆成两个类，`AutoConfiguration.imports` 里两行都登记。

其余条件：`@ConditionalOnClass(KafkaTemplate.class)` + `@ConditionalOnBean(KafkaTemplate.class)` + `@ConditionalOnMissingBean(MessageSender.class)`。也就是说：服务里已经有自定义 `MessageSender` 时，桥接模块不抢位置。注册的是 `KafkaTemplate<Object, Object>`，依赖 Boot 默认模板（`KafkaAutoConfiguration`）的泛型签名；服务自己声明成 `KafkaTemplate<String, String>` 时不会命中，需要显式提供一个 `KafkaTemplate<Object, Object>`。

## 6. 测试与验收

| 测试类 | 覆盖点 |
| --- | --- |
| `KafkaMessageSenderTest` | Mockito 的 `KafkaTemplate`：发送成功时 topic / key / header 正确；future 异常时抛 `IllegalStateException` 且带 messageId；`.get` 超时抛异常；线程被中断时保留中断标记 |
| `ReliableKafkaListenerTest` | 假去重器 + 假 handler：首次消费执行一次；重复消息不执行 handler；handler 抛异常时去重标记被移除且异常向上抛；header 缺失时回退 key |
| `ReliableMessageKafkaAutoConfigurationTest` | `ApplicationContextRunner`：有 `KafkaTemplate` 时装配 `KafkaMessageSender` 与 `ReliableKafkaListener`；服务自定义 `MessageSender` 时不覆盖；`enabled=false` 不装配；无 `KafkaTemplate` 静默跳过；与 core 同时装配时 `MessageSender` 实际是 `KafkaMessageSender`（钉住上面的顺序陷阱） |
| `KafkaReliableMessageIntegrationTest` | Testcontainers `apache/kafka:3.9.1` + `mysql:8.4`：真实 outbox 写入 → `dispatchOnce` → 原生 `KafkaConsumer` 拉到记录（断言 key、`athena-message-id` 头、payload）→ listener 消费成功 → 同一条记录再调一次断言 handler 不执行、去重表恰好一行；另一个用例把 producer 指向不可达地址，断言 `dispatchOnce` 记为 retried、库里仍是 `PENDING` 且 `retry_count=1`，不会误标 `SENT` |

验收标准：

1. `KafkaReliableMessageIntegrationTest` 全绿，链路是「真实 MySQL + 真实 Kafka」，不用 mock。
2. 发送侧失败必须能被 outbox 感知：`KafkaMessageSenderTest` 里 future 异常与超时两种都断言抛出。
3. 全量 `mvn -B -Pexamples,extensions clean install` 通过，新模块只在 `-Pextensions` 下参与构建。
4. 模块依赖里没有 web starter、没有 stream-kafka。

## 7. 改动清单（预估）

- 新增模块 `extensions/athena-component-reliable-message-kafka`：`KafkaMessageSender`、`ReliableKafkaListener`、`ReliableMessageHandler`、`ReliableMessageKafkaProperties`、`ReliableMessageKafkaAutoConfiguration`（发送侧）、`ReliableMessageKafkaConsumerAutoConfiguration`（消费侧）、`AutoConfiguration.imports`。生产者参数不落代码、不出样例文件，写在 `README.md` 的配置说明里。
- `extensions/pom.xml` 注册新模块（extensions 聚合）。
- 文档：本篇、`docs/design/README.md` 索引与「还没做的」、`TESTING.md` 登记集成测试、`README.md` 工程结构加一行。

## 8. 不做的事

- 不做自动建 topic：生产环境 topic 由平台侧统一管理，应用侧 `NewTopic` 容易把副本数写错（现有 demo 就写死了 3 副本，本地单节点起不来）。
- 不做消费端 DLT 的自动配置：它属于业务 Kafka 配置，和 outbox 的死信是两回事。
- 不做批量发送：outbox 一轮最多 50 条，逐条等 ack 更简单，也更容易定位是哪条失败。
- 不改 `OutboxDispatcher` 的重试策略：退避与上限已经验证过，桥接模块只负责「送出去」和「收进来」。