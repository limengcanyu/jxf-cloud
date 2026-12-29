# 同一个 topic 名，六处各写一遍

## 为什么做

下单事件的主题名 `order.created` 在仓库里写了 **6 遍**，分布在 4 个文件：

| 位置 | 写法 |
| --- | --- |
| `athena-order-service` · `OrderEventPublisher` | `public static final String DEFAULT_TOPIC = "order.created";` |
| `athena-order-service` · `application.yml` | `athena.order.event.topic: order.created` |
| `athena-point-service` · `application.yml` | `point.order-consumer.topic: order.created` |
| `athena-point-service` · `OrderCreatedPointConsumer` | `@KafkaListener(topics = "${point.order-consumer.topic:order.created}")` |
| `athena-alert-service` · `application.yml` | `alert.order-consumer.topic: order.created` |
| `athena-alert-service` · `OrderCreatedConsumer` | `@KafkaListener(topics = "${alert.order-consumer.topic:order.created}")` |

六处写法各自合法，编译、启动、测试全绿。三种失真都不会有任何地方报错：

1. **改了 yml、忘了改注解里的默认值**。`${key:default}` 的默认值在这个 key **不存在**时才生效——所以平时看不出问题，直到某次 Spring 上下文没加载到那份 yml（profile 覆盖、清单只注入了一半变量、测试里用 `@TestPropertySource` 聚焦），消费端静默退回到默认值订的 topic。若默认值已经和 yml 分叉，就是订错了主题，且日志里只有一行「subscribed to topics=[...]」。
2. **改了 key 名、忘改注解**。`point.order-consumer.topic` 改成 `point.consumer.topic` 而注解还写着旧 key → 默认值顶上，**配置项形同不存在**，改 yml 再也不会生效，也不会报错。Spring 对「引用了不存在的占位符」只在**没有默认值**时才抛异常，带默认值的一律安静通过。
3. **生产和消费各写错一个字符**（`order.created` / `order-created` / `order_created`）。生产端发到 A，消费端订 B。Kafka 允许任意 topic 自动创建，消息会安静地堆在 A，消费端 lag 一直是 0 但永远收不到东西——只有「消费停摆告警」按 lag 判断时才可能间接发现，而 lag 为 0 恰恰不会触发。

前两条是「同一事实两处写、改一处漏一处」，第三条是「两侧对同一个名字各有各的写法」。三种都符合这条主线一贯的形状。

## 在哪跑

只看**清单里真的部署了的服务**（与 `check_k8s_vars.py` 同一口径）：`services/*`、`monitor/*` 下写了 `spring.kafka` 或引用了 `@KafkaListener` 的模块。`extensions/athena-component-kafka` 的 `ReceiveMessageService` 用的是常量引用（`KafkaConstant.STRING_TOPIC`）而不是占位符，属于示例代码，不查。

## 落地：三条判据

`scripts/check_kafka_topics.py`（`--root` / `--selftest`）：

| 判据 | 拦的是什么 | 怎么判 |
| --- | --- | --- |
| ① 注解里的默认值必须等于 yml 里该 key 的值 | 改了 yml 忘改默认值 | 抽 `@KafkaListener(topics = "${K:D}")` 与 `@Value("${K:" + CONST + "}")`，在**同模块** `application.yml` 里按点分路径取 K 的值，与 D 逐字比较 |
| ② 被引用的 key 必须在同模块 yml 里显式配置 | 改了 key 名忘改注解（默认值静默顶上，配置形同不存在） | 同上取不到值时直接报错，并列出该 yml 里所有以 `topic` 结尾的 key，省一次翻文件 |
| ③ 消费侧订阅的 topic 必须有人生产 | 生产/消费各写错一个字符（消息堆在 A、B 永远空、lag 为 0 不告警） | 生产侧 = 带 `.topic` 的 `@Value` 默认值（常量需再解一层 `static final String`）；消费侧 = `@KafkaListener` 的 topic。要求 `消费集合 ⊆ 生产集合` |

判据 ③ 的方向是单向的：允许「生产了没人订」（未来可能给外部消费者），不允许「订了没人发」——后者一定是错的。

`--selftest` 七种：三处齐全且一致 → 绿；yml 与默认值不一致 → 红；key 在 yml 里不存在 → 红；消费侧订了一个没人发的 topic → 红；生产了没人订 → 绿（单向）；`@KafkaListener` 用常量而非占位符 → 不查；yml 缺失 → 红（判据 ② 无处校验，不能假装通过）。

## 验收

**反向三条**（各改一处、跑完还原）：

1. `point` 的 yml 改 `order_created` → 判据 ① 红：「注解默认值是 order.created，配置里是 order_created」；
2. `alert` 的 yml key 改 `alert.order-consumer.topic2`（注解不动）→ 判据 ② 红：「yml 里找不到这个 key，默认值会静默顶上」；
3. `point` 的 yml 与注解默认值**一起**改成 `order_created`（① 通过）→ 判据 ③ 红：「订阅的 order_created 没有任何生产者在发」。

**正向**：真实仓库 `3 个 yml / 3 个 java / 6 处 topic 引用，生产 1 个、消费 2 个` + `OK`。

**这条判据抓不抓得住真问题**：把 `point` 两侧一起改成 `order_created` 后实测（这是本件最有价值的一组数据）：

| 测试 | 结果 |
| --- | --- |
| `OrderCreatedPointConsumerTest`（4 条，直接调 `handle()`，不经 Kafka） | **全绿**——配置改了它一点感觉都没有 |
| `PointCreditConsumerIntegrationTest`（5 条，真实 Kafka） | **红 2 条**，每条挂满 **60.60 / 60.80 秒**，整类 **183.8 秒**，报 `首次投递应完成入账 expected: <true> but was: <false>` |

所以集成测试**能**抓到，但代价是「每条等满 60 秒、说一句不指出原因的话」。门禁的价值有三点：**秒级**（0.1 秒 vs 183.8 秒）、**说清原因**（「订阅的 order_created 没有任何生产者在发；生产侧 order.created」）、**覆盖没有集成测试的消费者**（alert 侧只有一个 IT 类，再多加一个消费者就没人为它写端到端了）。

原来这一节写的是「测试全绿、只有门禁红」——实测推翻了，按实测改。

## 不做

- **不扫 `extensions/` / `examples/`**。`ReceiveMessageService` 是示例组件，用常量而非占位符，扫进来只会制造「常量算不算 topic」的模糊边界。
- **不校验 topic 的分区数、保留期、命名风格**。这些是集群侧属性，仓库里没有第二份事实可比。
- **不启动 Spring 上下文做真实解析**。`${K:D}` 的语义（含嵌套占位符、profile 合并）由 Spring 负责，门禁只需保证「静态文本这一层没有分叉」；起上下文的代价是几十秒，换不到更多确定性。
- **不统一 key 命名**（把 `point.order-consumer.topic` / `alert.order-consumer.topic` 收成一个前缀）。命名是各服务自己的事，改名会牵动 yml、注解、测试三处，收益为零。
- **不改测试里的 `TOPIC` 常量**。端到端测试断言的是「Kafka 里出现这条消息」，它自己造 topic 是合理的；真要它跟着配置走，等于让测试依赖配置，反而更容易抖。
