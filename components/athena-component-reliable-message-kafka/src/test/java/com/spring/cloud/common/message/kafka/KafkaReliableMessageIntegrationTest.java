package com.spring.cloud.common.message.kafka;

import com.spring.cloud.common.message.config.ReliableMessageAutoConfiguration;
import com.spring.cloud.common.message.core.DispatchResult;
import com.spring.cloud.common.message.core.OutboxDispatcher;
import com.spring.cloud.common.message.core.OutboxMessagePublisher;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 端到端：业务发布 → outbox → 投递到真实 Kafka → 原生消费者校验落盘内容 → 用监听模板消费一次。
 * <p>
 * 这里刻意不用 Spring 的消费容器，直接拿 {@link KafkaConsumer} 拉，是为了断言「真正发出去的是什么」，
 * 而不是断言「框架认为发出去的是什么」。
 */
class KafkaReliableMessageIntegrationTest {

    private static final String TOPIC = "athena.point.increase";

    private static final KafkaContainer KAFKA =
            new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.1"))
                    .withLabel("io.jxf.project", "jxf-cloud");

    static {
        KAFKA.start();
        createTopic();
    }

    @Test
    @DisplayName("发布 → 投递 → Kafka 里有正确的 key/头/内容 → 消费一次，重复被挡")
    void deliversAndConsumesOnce() {
        withContext(kafkaProducerFactory(KAFKA.getBootstrapServers()), context -> {
            JdbcTemplate jdbcTemplate = context.getBean(JdbcTemplate.class);
            MySqlOutboxTestSupport.clean(jdbcTemplate);
            OutboxMessagePublisher publisher = context.getBean(OutboxMessagePublisher.class);
            OutboxDispatcher dispatcher = context.getBean(OutboxDispatcher.class);

            publisher.publish("msg-it-1", TOPIC, "{\"point\":10}");
            DispatchResult result = dispatcher.dispatchOnce();

            assertEquals(1, result.sent());
            assertEquals("SENT", jdbcTemplate.queryForObject(
                    "SELECT status FROM athena_outbox_message WHERE message_id = ?", String.class, "msg-it-1"));

            ConsumerRecord<String, String> record = pollOne(TOPIC);
            assertNotNull(record, "Kafka 里应该有这条消息");
            assertEquals("msg-it-1", record.key());
            assertEquals("{\"point\":10}", record.value());
            assertEquals("msg-it-1", new String(record.headers()
                    .lastHeader(KafkaMessageSender.HEADER_MESSAGE_ID).value(), StandardCharsets.UTF_8));

            ReliableKafkaListener listener = context.getBean(ReliableKafkaListener.class);
            AtomicInteger handled = new AtomicInteger();
            assertTrue(listener.onMessage(record, "point-increase", (topic, payload) -> handled.incrementAndGet()));
            assertFalse(listener.onMessage(record, "point-increase", (topic, payload) -> handled.incrementAndGet()));

            assertEquals(1, handled.get());
            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM athena_consumed_message WHERE consumer = ? AND message_id = ?",
                    Integer.class, "reliable-message-kafka-it:point-increase", "msg-it-1"));
        });
    }

    @Test
    @DisplayName("broker 不可达时状态回到待投递并累计重试次数，不会标成已发")
    void marksRetryWhenBrokerUnavailable() {
        Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, "127.0.0.1:1");
        props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, 1000);
        props.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 500);
        props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 1000);
        props.put(ProducerConfig.RETRIES_CONFIG, 0);

        withContext(new DefaultKafkaProducerFactory<>(props), context -> {
            JdbcTemplate jdbcTemplate = context.getBean(JdbcTemplate.class);
            MySqlOutboxTestSupport.clean(jdbcTemplate);
            OutboxMessagePublisher publisher = context.getBean(OutboxMessagePublisher.class);
            OutboxDispatcher dispatcher = context.getBean(OutboxDispatcher.class);

            publisher.publish("msg-it-2", TOPIC, "{}");
            DispatchResult result = dispatcher.dispatchOnce();

            assertEquals(1, result.retried());
            assertEquals(0, result.sent());
            Map<String, Object> row = jdbcTemplate.queryForMap(
                    "SELECT status, retry_count FROM athena_outbox_message WHERE message_id = ?", "msg-it-2");
            assertEquals("PENDING", row.get("status"));
            assertEquals(1, ((Number) row.get("retry_count")).intValue());
        });
    }

    private ProducerFactory<Object, Object> kafkaProducerFactory(String bootstrapServers) {
        Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        return new DefaultKafkaProducerFactory<>(props);
    }

    /**
     * 上下文用 {@link ApplicationContextRunner} 起，跑完即关，所以断言必须写在回调里。
     */
    private void withContext(ProducerFactory<Object, Object> factory,
                             Consumer<ConfigurableApplicationContext> assertions) {
        DataSource dataSource = MySqlOutboxTestSupport.dataSource();
        KafkaTemplate<Object, Object> kafkaTemplate = new KafkaTemplate<>(factory);
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ReliableMessageAutoConfiguration.class,
                        ReliableMessageKafkaAutoConfiguration.class,
                        ReliableMessageKafkaConsumerAutoConfiguration.class))
                .withBean(DataSource.class, () -> dataSource)
                .withBean(JdbcTemplate.class, () -> new JdbcTemplate(dataSource))
                .withBean(PlatformTransactionManager.class,
                        () -> new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource))
                .withBean(KafkaTemplate.class, () -> kafkaTemplate)
                .withPropertyValues("spring.application.name=reliable-message-kafka-it",
                        "athena.reliable-message.dispatch-interval=1h",
                        "athena.reliable-message.instance-id=it-1")
                .run(assertions::accept);
    }

    private ConsumerRecord<String, String> pollOne(String topic) {
        Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "it-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(List.of(topic));
            Instant deadline = Instant.now().plus(Duration.ofSeconds(30));
            while (Instant.now().isBefore(deadline)) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(500));
                if (!records.isEmpty()) {
                    return records.iterator().next();
                }
            }
            return null;
        }
    }

    private static void createTopic() {
        Map<String, Object> props = Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        try (Admin admin = Admin.create(props)) {
            admin.createTopics(List.of(new NewTopic(TOPIC, 1, (short) 1))).all().get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("创建测试 topic 失败", e);
        }
    }
}
