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

新建 `components/athena-component-reliable-message-kafka`，只依赖 `athena-component-reliable-message`（拿 `MessageSender` / `OutboxMessage` / `MessageDeduplicator`）和 `spring-kafka`，不带任何 web 依赖。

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

- 新增模块 `components/athena-component-reliable-message-kafka`：`KafkaMessageSender`、`ReliableKafkaListener`、`ReliableMessageHandler`、`ReliableMessageKafkaProperties`、`ReliableMessageKafkaAutoConfiguration`（发送侧）、`ReliableMessageKafkaConsumerAutoConfiguration`（消费侧）、`AutoConfiguration.imports`。生产者参数不落代码、不出样例文件，写在 `README.md` 的配置说明里。
- `extensions/pom.xml` 注册新模块（extensions 聚合）。
- 文档：本篇、`docs/design/README.md` 索引与「还没做的」、`TESTING.md` 登记集成测试、`README.md` 工程结构加一行。

## 8. 不做的事

- 不做自动建 topic：生产环境 topic 由平台侧统一管理，应用侧 `NewTopic` 容易把副本数写错（现有 demo 就写死了 3 副本，本地单节点起不来）。
- 不做消费端 DLT 的自动配置：它属于业务 Kafka 配置，和 outbox 的死信是两回事。
- 不做批量发送：outbox 一轮最多 50 条，逐条等 ack 更简单，也更容易定位是哪条失败。
- 不改 `OutboxDispatcher` 的重试策略：退避与上限已经验证过，桥接模块只负责「送出去」和「收进来」。
## 9. 接入 order-service（生产侧，已实现）

桥接模块做完后一直是「能用但没人用」。这一节把它接到真实业务上：下单成功后发一条 `order.created`，供后续积分、通知、对账消费。

### 9.1 关键决定：在业务事务里写 outbox，不在业务里发 Kafka

`OrderServiceImpl.placeOrder` 已经是 `@GlobalTransactional` + `@Transactional`：插订单表 → 调库存 → 成功返回。这里插入 outbox 与插订单表共用同一个本地事务，顺序是：

```
insert order_tbl
  ↓
stockFeignClient.deduct(...) → 非成功码抛 503（事务回滚，什么都不发）
  ↓
outboxMessagePublisher.publish("order-created:" + order.getId(), "order.created", json)
  ↓
事务提交 → 后台 OutboxDispatchScheduler 投递到 Kafka
```

如果把 `kafkaTemplate.send` 直接写进业务方法，就回到双写问题：订单提交了、Kafka 挂了，消息永久丢失；或者 Kafka 发了、订单回滚，下游收到一条不存在的订单。outbox 的作用正是把「必须发」变成「先落库、必定发」。

**发布位置放在下游调用成功之后**：`requireSuccess` 抛异常时整个事务回滚，outbox 那行 INSERT 也一起回滚，所以「库里有这条消息」与「订单真的成功了」严格等价。

### 9.2 messageId 与事件内容

- `messageId = "order-created:" + order.getId()`。订单 id 是自增主键，一单一 ID；用业务主键而不是随机 UUID，好处是排查时能直接从订单号反推消息，且 `uk_message_id` 天然挡住「同一订单被发布两次」。
- 冲突时的语义：`publish` 遇 `DuplicateKeyException` 会抛出，事务失败。这是有意的——同一订单发两条事件属于代码错误（比如重复调用发布），让它显性失败，比悄悄吞掉更容易发现。
- 事件体 `OrderCreatedEvent(orderId, userId, commodityCode, count, money, createdAt)`，fastjson2 序列化成 JSON 字符串放进 payload。只放消费方真正需要的字段，不放整单结算细节，避免事件变成第二份订单表。

### 9.3 用组件总开关保住「降级测试只测降级」

可靠消息的自动装配本来就有 `@ConditionalOnProperty(prefix = "athena.reliable-message", name = "enabled", havingValue = "true", matchIfMissing = true)`，这次在 order-service 里第一次真的用上它：`athena.reliable-message.enabled=false` 时 outbox、调度器一个都不装配。

order-service 里 `OrderServiceImpl` 用 `@Autowired(required = false) OrderEventPublisher` 注入发布器，发布器再用 `ObjectProvider<OutboxMessagePublisher>` 拿 outbox：

- 可靠消息组件开着 → 正常发事件；
- 组件关掉（`athena.reliable-message.enabled=false`）→ 不装配 outbox，`OrderEventPublisher` 拿不到 publisher，只记一条 warn，**下单照常成功**。

即「发事件」是下单的附加动作，不是下单的前置条件。熔断降级那条集成测试就是这么用的：它只关心熔断，显式关掉可靠消息，不引入 Kafka 依赖。

### 9.4 配置

```yaml
spring:
  kafka:
    bootstrap-servers: ${KAFKA_BOOTSTRAP_SERVERS:localhost:9092}
    producer:
      acks: all
      properties:
        enable.idempotence: true
athena:
  order:
    event:
      enabled: true          # 关掉则下单不发事件
      topic: order.created
  reliable-message:
    dispatch-interval: 5s
    kafka:
      send-timeout: 5s       # 小于 lock-timeout(60s)，否则 SENDING 被回收导致重复投递
```

数据库需要 `docs/sql/reliable-message.sql` 里的两张表，与 `docs/sql/order.sql` 同库（同一个 MySQL 实例，`seata_order` 库）。

### 9.5 测试与验收

| 测试类 | 覆盖点 |
| --- | --- |
| `OrderServiceImplTest`（补 2 个） | 下单成功时发布器被调用且事件字段正确；下游降级抛异常时**不发布**（发布器零调用） |
| `OrderCreatedKafkaIntegrationTest` | 完整上下文 + 真实 MySQL（`order.sql` + `reliable-message.sql`）+ 真实 `apache/kafka:3.9.1` + 库存桩：HTTP 下单 200 → 订单落库 → outbox 自动投递为 `SENT` → 原生 `KafkaConsumer` 拉到记录，key 与 `athena-message-id` 头都是 `order-created:{id}`，payload 含 userId/commodityCode/count/money |
| `PlaceOrderDegradeIntegrationTest`（改） | 显式 `athena.reliable-message.enabled=false`，保持「只测熔断」的定位，不因为引入 Kafka 而变慢或变脆 |

验收标准：

1. 下单成功 → Kafka 里真有这条消息，且 key/header/payload 与订单一致。
2. 下游降级 → 无事件、无 outbox 行（由事务回滚保证，单测断言发布器零调用）。
3. 关掉可靠消息组件时下单链路不受影响。
4. 全量 `mvn -B -Pexamples,extensions clean install` 通过。

### 9.6 不做的事

- 本服务不消费 `order.created`。自产自消没有业务意义，消费方应该是积分/通知/对账服务；`ReliableKafkaListener` 已就绪，接消费是下一件事。
- 不做事件版本化与 schema registry。payload 是 JSON 字符串，字段只增不减，消费方按需兼容；等真出现不兼容变更再引入版本字段。
- 不把 `order.created` 的音量做大：只在下单成功时发一条，扣库存/加积分仍在同步调用链里，事件用于「事后动作」，不用于替代主流程。

## 10. 消费侧接入（alert-service）

第一个真实消费者是 `alert-service` 消费 `order.created` 打通知日志，完整设计与配置见 [order-created-consumer.md](order-created-consumer.md)。本节只记消费侧落地时对桥接模块的补充：

- 新增 `athena.reliable-message.dispatch-enabled`（默认 `true`）。只消费不发消息的服务置 `false`，`OutboxDispatchScheduler` 不装配，避免每 5 秒空扫一遍 outbox 表；`OutboxStore`/`OutboxDispatcher` 仍在，不影响存在发送需求的场景。
- 消费侧去重要求持久化，所以接入服务必须有数据库。`alert-service` 原本无数据源，这一件给它加了 MySQL，只用于 `athena_consumed_message`。
- 异常必须 rethrow：重试策略由业务侧声明的 `DefaultErrorHandler` 决定（`alert-service` 用 `FixedBackOff(1s, 3)`），桥接模块不替业务决定重试次数。

## 11. 消费侧指标与告警

### 11.1 为什么要在监听器里打点

在这之前，「重复消息被挡下」和「业务一直失败」只体现在日志行里。线上要看这两个信号得去翻日志，而它们恰好是两种完全不同的病：

- 重复率高 → 上游重复投递，或消费实例反复重启导致 offset 回退；
- 失败数在涨 → 自己的处理逻辑有问题，重试 3 次后消息被丢弃，等于在丢数据。

所以埋在唯一的收口 `ReliableKafkaListener.onMessage` 里，业务侧不用记得打点。

### 11.2 指标口径

| 指标 | 类型 | 标签 | 说明 |
| --- | --- | --- | --- |
| `athena.consumer.messages` | Counter | `consumer`（`consumerId:handlerName`）、`result`=`processed` / `duplicate` / `failed` | 三个结果共用一个 Counter，告警用 `sum by (result)` 一次拿全 |
| `athena.consumer.duration` | Timer | `consumer` | 只在 `processed` 时记录 |

三点取舍：

1. **`result` 用固定值而不是自由文本**：告警表达式写死了 `result="failed"`，标签值一改告警就静默失效，所以测试里直接把标签值断言死。
2. **`duration` 只在真正执行时记录**：被去重挡下的那次几乎没有业务耗时，混进去会把平均耗时拉低，掩盖真实的变慢。
3. **耗时为「一次消费」的耗时**，含去重标记写入与事务提交，不含 Kafka 的排队与重试等待——这是业务方唯一能优化的部分。

### 11.3 micrometer 仍然是 optional

可靠消息组件的原则是「没装 micrometer 也能用」。这里用接口隔离：

- `ConsumerMetricsRecorder`：`processed` / `duplicate` / `failed` 三个方法，带一个 `NOOP` 实现；
- `MicrometerConsumerMetricsRecorder`：真实实现，字段类型是 `MeterRegistry`；
- 装配：`ReliableMessageKafkaConsumerAutoConfiguration` 内的嵌套 `@Configuration` 加 `@ConditionalOnClass(MeterRegistry.class)`，再取 `ObjectProvider<MeterRegistry>`，取不到就返回 `NOOP`。

监听器只依赖 `ConsumerMetricsRecorder`，永远不需要判断 micrometer 在不在。`ReliableKafkaListener` 保留两参数构造函数（默认 `NOOP`），已有调用方与测试都不用改。

### 11.4 告警规则

`deploy/monitoring/prometheus/rules/athena-consumer.yml`（`promtool check rules` 通过，3 条）：

| 告警 | 表达式 | 级别 | 判据 |
| --- | --- | --- | --- |
| `AthenaConsumerFailed` | `sum by (consumer)(increase(...{result="failed"}[5m])) > 0`，持续 5 分钟 | critical | 失败不是概率问题，出现就该看 |
| `AthenaConsumerDuplicateSpike` | 重复速率 / 总速率，持续 15 分钟，阈值 0.3 | warning | 少量重复是 at-least-once 的正常代价，超过 30% 才是异常 |
| `AthenaConsumerSlow` | `sum(rate(duration_sum)) / sum(rate(duration_count)) > 1`，持续 15 分钟 | warning | 平均单条超过 1 秒，配 `for` 避开启动期抖动 |

`duplicate` 的阈值刻意不用 `> 0`：正常重投、实例重启都会产生少量重复，用 0 做阈值只会制造噪音。

### 11.6 从「处理得对不对」到「有没有在落后」

上面三个指标都基于「已经消费到的那条消息」，回答不了「还有多少条没处理」：消费停摆时计数器只是不涨，没流量时它也不涨，两者无法区分。

补上的部分单独成篇：[消费停摆检测](consumer-lag.md)。一句话是：用 `AdminClient` 定时采「组已提交 offset 与分区最新 offset」，落成 `athena.kafka.consumer.lag{group,topic,partition}`，再配 `members==0 且 lag>0` 的停摆告警。它默认关闭，与原三个指标互不影响。

### 11.5 验收

| 测试类 | 覆盖点 |
| --- | --- |
| `MicrometerConsumerMetricsRecorderTest` | 三种结果落到不同 `result` 标签、耗时只记在执行的那次上、`NOOP` 不产生任何 meter |
| `ReliableKafkaListenerMetricsTest` | 成功/重复/异常分别记 `processed`/`duplicate`/`failed`、异常仍原样抛出、两参数构造不 NPE |

桥接模块用例 16 → 23；`KafkaReliableMessageIntegrationTest` 与三条已有消费链路（order 生产、alert 通知、point 入账）在装配后仍全绿——指标是旁路，不允许影响消费语义。

