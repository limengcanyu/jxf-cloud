package com.spring.cloud.alert.service.consumer;

import com.spring.cloud.common.message.core.OutboxDispatchScheduler;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 消费侧端到端：真实 Kafka 生产一条带 {@code athena-message-id} 头的 {@code order.created}，
 * 验证「处理一次 → 重复消息被去重表挡下 → 只消费不发消息时不启投递定时器」。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class OrderCreatedConsumerIntegrationTest {

    private static final String TOPIC = "order.created";

    private static final String MESSAGE_HEADER = "athena-message-id";

    private static final String EXPECTED_CONSUMER = "spring-cloud-alert-service:" + OrderCreatedConsumer.HANDLER_NAME;

    private static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withDatabaseName("alert")
            .withUsername("test")
            .withPassword("test")
            .withUrlParam("connectTimeout", "5000")
            .withUrlParam("socketTimeout", "60000");

    private static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.1"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withStartupTimeout(Duration.ofMinutes(3))
            .withEnv("KAFKA_HEAP_OPTS", "-Xmx512m -Xms256m");

    static {
        MYSQL.start();
        initSchema();
        KAFKA.start();
        createTopic();
    }

    @Autowired
    private OrderCreatedConsumer consumer;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ApplicationContext applicationContext;

    @DynamicPropertySource
    static void overrides(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
    }

    @BeforeEach
    void cleanConsumed() {
        jdbcTemplate.update("DELETE FROM athena_consumed_message");
    }

    @Test
    @DisplayName("订单事件只处理一次，重复消息被去重表挡下")
    void consumesOnceAndDeduplicates() throws Exception {
        String messageId = "order-created:" + UUID.randomUUID();
        String payload = """
                {"orderId":11,"userId":"u-9","commodityCode":"P001","count":1,"money":9.90,
                 "createdAt":"2026-12-10T09:00:00Z"}""";

        send(messageId, payload);
        await(() -> consumer.handledCount() == 1, "消费者应处理这条事件");

        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM athena_consumed_message WHERE consumer = ?", Integer.class, EXPECTED_CONSUMER));
        assertEquals(messageId, jdbcTemplate.queryForObject(
                "SELECT message_id FROM athena_consumed_message WHERE consumer = ?", String.class, EXPECTED_CONSUMER));

        // 重发同一条：去重表挡住，业务不再执行
        send(messageId, payload);
        TimeUnit.SECONDS.sleep(3);
        assertEquals(1, consumer.handledCount());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM athena_consumed_message", Integer.class));
    }

    @Test
    @DisplayName("只消费不发消息的服务不起 outbox 投递定时器")
    void doesNotStartOutboxDispatcher() {
        assertEquals(0, applicationContext.getBeanNamesForType(OutboxDispatchScheduler.class).length);
    }

    private static void send(String messageId, String payload) throws Exception {
        Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        try (Producer<String, String> producer = new KafkaProducer<>(props)) {
            ProducerRecord<String, String> record = new ProducerRecord<>(TOPIC, messageId, payload);
            record.headers().add(MESSAGE_HEADER, messageId.getBytes(StandardCharsets.UTF_8));
            producer.send(record).get(10, TimeUnit.SECONDS);
        }
    }

    private static void await(BooleanSupplier condition, String message) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            TimeUnit.MILLISECONDS.sleep(200);
        }
        assertTrue(condition.getAsBoolean(), message);
    }

    private static void createTopic() {
        Map<String, Object> props = new HashMap<>();
        props.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        try (Admin admin = Admin.create(props)) {
            admin.createTopics(List.of(new NewTopic(TOPIC, 1, (short) 1))).all().get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("创建 topic 失败：" + TOPIC, e);
        }
    }

    private static void initSchema() {
        String script = readSchemaScript();
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(),
                MYSQL.getPassword());
             Statement statement = connection.createStatement()) {
            for (String rawSql : script.split(";")) {
                String sql = stripComments(rawSql);
                if (!sql.isEmpty()) {
                    statement.execute(sql);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("初始化可靠消息表失败", e);
        }
    }

    private static String stripComments(String sql) {
        return Arrays.stream(sql.split("\n"))
                .filter(line -> !line.trim().startsWith("--"))
                .collect(Collectors.joining("\n"))
                .trim();
    }

    private static String readSchemaScript() {
        Path[] candidates = {Path.of("docs/sql/reliable-message.sql"),
                Path.of("../../docs/sql/reliable-message.sql"),
                Path.of("../../../docs/sql/reliable-message.sql")};
        for (Path candidate : candidates) {
            if (Files.exists(candidate)) {
                try {
                    return Files.readString(candidate);
                } catch (IOException e) {
                    throw new IllegalStateException("读取 " + candidate + " 失败", e);
                }
            }
        }
        throw new IllegalStateException("未找到 docs/sql/reliable-message.sql，集成测试无法初始化表结构");
    }
}
