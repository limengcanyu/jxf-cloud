package com.spring.cloud.common.message.kafka.lag;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实 Kafka：造 3 条消息并把 offset 提交到 0 → lag=3；消费到 3 并提交 → lag=0。
 *
 * <p>刻意先用一个真消费者提交 offset 0 再关闭它，这样消费组有已提交位点但没有成员，
 * 正好复现「消息堆着、没人干活」的停摆现场。</p>
 */
@DisplayName("lag 采集对接真实 Kafka")
class ConsumerLagCollectorIntegrationTest {

    private static final String TOPIC = "athena.lag.it";

    private static final String GROUP = "athena-lag-it-" + UUID.randomUUID();

    private static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.1"))
            .withLabel("io.jxf.project", "jxf-cloud");

    static {
        KAFKA.start();
        try (Admin admin = Admin.create(Map.of(
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic(TOPIC, 1, (short) 1))).all().get();
        } catch (Exception error) {
            throw new IllegalStateException("建 topic 失败", error);
        }
    }

    @AfterAll
    static void stopKafka() {
        KAFKA.stop();
    }

    private static Map<String, Object> consumerConfig() {
        Map<String, Object> config = new HashMap<>();
        config.put("bootstrap.servers", KAFKA.getBootstrapServers());
        config.put("group.id", GROUP);
        config.put("key.deserializer", StringDeserializer.class.getName());
        config.put("value.deserializer", StringDeserializer.class.getName());
        config.put("auto.offset.reset", "earliest");
        config.put("enable.auto.commit", "false");
        return config;
    }

    private static void produce(int count) throws Exception {
        Map<String, Object> config = new HashMap<>();
        config.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        config.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        config.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(config)) {
            for (int index = 0; index < count; index++) {
                producer.send(new ProducerRecord<>(TOPIC, "k" + index, "v" + index)).get();
            }
        }
    }

    private static void commit(TopicPartition partition, long offset) {
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(consumerConfig())) {
            consumer.assign(List.of(partition));
            consumer.commitSync(Map.of(partition, new OffsetAndMetadata(offset)));
        }
    }

    @Test
    @DisplayName("提交 offset 0 后关闭消费者：lag=3 且成员数为 0")
    void reportsLagWhenNobodyConsumes() throws Exception {
        TopicPartition partition = new TopicPartition(TOPIC, 0);
        produce(3);
        commit(partition, 0);

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ConsumerLagMetrics metrics = new ConsumerLagMetrics(registry);
        try (ConsumerLagCollector collector = new ConsumerLagCollector(KAFKA.getBootstrapServers())) {
            ConsumerLagSnapshot snapshot = collector.collect(List.of(GROUP), List.of("athena."));

            assertThat(snapshot.partitions())
                    .containsExactly(new PartitionLag(GROUP, TOPIC, 0, 3));
            assertThat(snapshot.members()).containsEntry(GROUP, 0);

            metrics.publish(snapshot);
        }
        assertThat(metrics.lagOf(GROUP, TOPIC, 0)).isEqualTo(3);
        assertThat(metrics.membersOf(GROUP)).isZero();
        assertThat(metrics.successFlag()).isEqualTo(1);
        registry.close();
    }

    @Test
    @DisplayName("追平到 latest 后 lag 归零")
    void reportsZeroWhenCaughtUp() throws Exception {
        TopicPartition partition = new TopicPartition(TOPIC, 0);
        commit(partition, 3);

        try (ConsumerLagCollector collector = new ConsumerLagCollector(KAFKA.getBootstrapServers())) {
            ConsumerLagSnapshot snapshot = collector.collect(List.of(GROUP), List.of());

            assertThat(snapshot.partitions()).containsExactly(new PartitionLag(GROUP, TOPIC, 0, 0));
        }
    }

    @Test
    @DisplayName("topic 前缀不匹配时不产出任何行")
    void filtersOutUnrelatedTopics() throws Exception {
        try (ConsumerLagCollector collector = new ConsumerLagCollector(KAFKA.getBootstrapServers())) {
            ConsumerLagSnapshot snapshot = collector.collect(List.of(GROUP), List.of("other."));

            assertThat(snapshot.partitions()).isEmpty();
            assertThat(snapshot.members()).containsEntry(GROUP, 0);
        }
    }

    @Test
    @DisplayName("broker 不可达时整体抛出，由调用方标记 unknown")
    void throwsWhenBrokerUnreachable() {
        try (ConsumerLagCollector collector = new ConsumerLagCollector("localhost:1")) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> collector.collect(List.of(GROUP), List.of()))
                    .isInstanceOf(Exception.class);
        } catch (Exception ignored) {
            // close 时也可能抛，忽略
        }
    }

    @Test
    @DisplayName("采集耗时远小于采集间隔")
    void collectsWithinReasonableTime() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ConsumerLagProperties properties = new ConsumerLagProperties();
        properties.setInterval(Duration.ofSeconds(30));
        ConsumerLagMonitor monitor = new ConsumerLagMonitor(properties,
                new ConsumerLagCollector(KAFKA.getBootstrapServers()),
                new ConsumerLagMetrics(registry), List.of(GROUP));

        long start = System.currentTimeMillis();
        monitor.collectOnce();
        long elapsed = System.currentTimeMillis() - start;

        assertThat(elapsed).isLessThan(10_000L);
        assertThat(registry.find(ConsumerLagMetrics.SUCCESS_METRIC).gauge().value()).isEqualTo(1.0);
        monitor.stop();
        registry.close();
    }
}
