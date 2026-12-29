package com.spring.cloud.point.service.consumer;

import com.spring.cloud.point.service.credit.PointCreditRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import com.spring.cloud.point.service.service.PointService;
import com.spring.cloud.point.service.service.impl.PointServiceImpl;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 入账链路端到端：真实 Kafka 生产订单事件 → 消费者入账 → 真实 MySQL 里核对余额与流水。
 *
 * <p>最关键的用例是最后一步：删掉消费去重表那一行再重发同一条消息，模拟「去重键已归档」，
 * 断言余额仍然只加一次——这是 {@code point_flow.uk_message_id} 存在的理由。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.profiles.active=dev",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "seata.enabled=false",
        "logging.file.name=target/logs/point-credit-test.log"
})
class PointCreditConsumerIntegrationTest {

    private static final String TOPIC = "order.created";

    private static final String MESSAGE_HEADER = "athena-message-id";

    private static final String EXPECTED_CONSUMER = "spring-cloud-point-service:" + OrderCreatedPointConsumer.HANDLER_NAME;

    private static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withDatabaseName("seata_point")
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
        KAFKA.start();
        initSchema();
        createTopic();
    }

    @Autowired
    private OrderCreatedPointConsumer consumer;

    @Autowired
    private PointService pointService;

    @Autowired
    private PointCreditRepository creditRepository;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @DynamicPropertySource
    static void overrides(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
    }

    @BeforeEach
    void clean() {
        jdbcTemplate.update("DELETE FROM point_idempotency_conflict");
        jdbcTemplate.update("DELETE FROM point_flow");
        jdbcTemplate.update("DELETE FROM point_tbl");
        jdbcTemplate.update("DELETE FROM point_lot");
        jdbcTemplate.update("DELETE FROM athena_consumed_message");
    }

    @Test
    @DisplayName("事件入账一次；重复投递被去重表挡下；去重键被归档后仍靠流水唯一键兜住")
    void creditsOnceEvenAfterDedupeKeyArchived() throws Exception {
        int orderId = Math.abs(UUID.randomUUID().hashCode() % 1_000_000);
        String userId = "U-" + orderId;
        String messageId = "order-created:" + orderId;
        String payload = """
                {"orderId":%d,"userId":"%s","commodityCode":"P001","count":2,"money":10.00,
                 "createdAt":"2026-12-10T09:00:00Z"}""".formatted(orderId, userId);

        int creditedBefore = consumer.creditedCount();
        send(messageId, payload);
        await(() -> consumer.creditedCount() == creditedBefore + 1, "首次投递应完成入账");

        assertEquals(10, balance(userId));
        assertEquals(1, creditRepository.countFlow(messageId));
        assertEquals(1, consumedRows());

        // 指标是旁路但不能是死的：真实服务里要能在 /actuator/prometheus 看到这次消费
        Counter processed = meterRegistry.find("athena.consumer.messages")
                .tag("consumer", EXPECTED_CONSUMER).tag("result", "processed").counter();
        assertTrue(processed != null && processed.count() >= 1, "处理成功应记进 athena.consumer.messages");

        // 1. 同一 messageId 再投一次：去重表直接挡下，业务不执行
        send(messageId, payload);
        TimeUnit.SECONDS.sleep(3);
        assertEquals(creditedBefore + 1, consumer.creditedCount());
        assertEquals(10, balance(userId));
        assertEquals(1, consumedRows());

        // 2. 清掉去重键（模拟 archive 按 retention 删除），再投一次：业务层唯一键必须兜住
        jdbcTemplate.update("DELETE FROM athena_consumed_message WHERE consumer = ?", EXPECTED_CONSUMER);
        send(messageId, payload);
        await(() -> consumedRows() == 1, "重放的消息应重新写入去重表");
        TimeUnit.SECONDS.sleep(2);

        assertEquals(creditedBefore + 1, consumer.creditedCount(), "去重键归档后重放不应重复入账");
        assertEquals(10, balance(userId), "余额必须还是一次入账的结果");
        assertEquals(1, creditRepository.countFlow(messageId), "流水仍然只有一条");
    }

    @Test
    @DisplayName("同一个 messageId 换了账户或金额：不入账、不动原账，记 reused")
    void rejectsReusedMessageId() {
        int orderId = Math.abs(UUID.randomUUID().hashCode() % 1_000_000);
        String userId = "REUSE-" + orderId;
        String messageId = "order-created:" + orderId;
        double reusedBefore = counter("reused");
        double appliedBefore = counter("applied");
        assertTrue(pointService.creditOnce(messageId, userId, 7, orderId));

        assertFalse(pointService.creditOnce(messageId, userId + "-other", 7, orderId), "换账户不能入账");
        assertFalse(pointService.creditOnce(messageId, userId, 9, orderId), "换金额不能入账");

        assertEquals(7, balance(userId), "原账不能被改动");
        assertEquals(0, balance(userId + "-other"), "换账户的那次不能给新账户建行");
        assertEquals(1, creditRepository.countFlow(messageId), "流水仍然只有一条");
        assertEquals(1, lotCount(userId), "不能多建批");
        assertEquals(0, lotCount(userId + "-other"));
        assertEquals(2, counter("reused") - reusedBefore);
        assertEquals(2, conflicts("CREDIT", messageId), "两次冲突各记一行明细");
        assertEquals(1, counter("applied") - appliedBefore, "只有第一次真入账");
    }

    @Test
    @DisplayName("同订单改金额重放：消费不抛、不错账，靠 reused 指标暴露")
    void reusedMessageDoesNotStallConsumer() throws Exception {
        int orderId = Math.abs(UUID.randomUUID().hashCode() % 1_000_000);
        String userId = "REPLAY-" + orderId;
        String messageId = "order-created:" + orderId;
        double reusedBefore = counter("reused");
        int creditedBefore = consumer.creditedCount();
        send(messageId, firstPayload(orderId, userId));
        await(() -> consumer.creditedCount() == creditedBefore + 1, "首条事件应完成入账");

        // 换一个去重键（模拟运维重放），但 orderId 与金额对不上：业务层必须认出「不是同一笔」
        send("replay-" + UUID.randomUUID(), secondPayload(orderId, userId));
        await(() -> consumedRows() == 2, "重放的消息应被消费掉（写入去重表），不能卡在退避里");

        await(() -> counter("reused") - reusedBefore >= 1, "重放的脏事件应记 reused");
        assertEquals(creditedBefore + 1, consumer.creditedCount(), "第二次不应算入账成功");
        assertEquals(10, balance(userId), "余额仍是首条事件的 10 分");
        assertEquals(1, creditRepository.countFlow(messageId));
        assertEquals(1, counter("reused") - reusedBefore);
    }

    @Test
    @DisplayName("新用户首次入账自动建账户，不再 NPE")
    void createsAccountOnFirstCredit() {
        int orderId = Math.abs(UUID.randomUUID().hashCode() % 1_000_000);
        String userId = "NEW-" + orderId;

        assertTrue(pointService.creditOnce("order-created:" + orderId, userId, 7, orderId));
        assertEquals(7, balance(userId));

        // 再来一笔，累加到同一账户
        assertTrue(pointService.creditOnce("order-created:" + orderId + "-2", userId, 3, orderId));
        assertEquals(10, balance(userId));
    }

    @Test
    @DisplayName("入账同时建批：到期时间按 ttl 计算，重复入账不重复建批")
    void createsLotWithTtlOnCredit() {
        int orderId = Math.abs(UUID.randomUUID().hashCode() % 1_000_000);
        String userId = "LOT-" + orderId;
        String messageId = "order-created:" + orderId;

        assertTrue(pointService.creditOnce(messageId, userId, 5, orderId));

        assertEquals(1, lotCount(userId));
        assertEquals(5, lotTotal(userId));
        LocalDateTime expireAt = jdbcTemplate.queryForObject(
                "SELECT expire_at FROM point_lot WHERE message_id = ?", LocalDateTime.class, messageId);
        assertNotNull(expireAt, "默认 ttl=365d，应算出到期时间");
        long days = Duration.between(LocalDateTime.now(), expireAt).toDays();
        assertTrue(days >= 364 && days <= 365, "到期时间应约为 365 天后，实际 " + days + " 天");

        assertFalse(pointService.creditOnce(messageId, userId, 5, orderId), "重复消息不应再次入账");
        assertEquals(1, lotCount(userId), "重复消息不应重复建批");
        assertEquals(5, lotTotal(userId));
        assertEquals(5, balance(userId));
    }

    private int conflicts(String kind, String bizKey) {
        Integer total = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM point_idempotency_conflict WHERE kind = ? AND biz_key = ?",
                Integer.class, kind, bizKey);
        return total == null ? 0 : total;
    }

    private double counter(String result) {
        Counter counter = meterRegistry.find(PointServiceImpl.CREDIT_METRIC).tag("result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    private static String firstPayload(int orderId, String userId) {
        return "{\"orderId\":" + orderId + ",\"userId\":\"" + userId + "\",\"commodityCode\":\"P001\","
                + "\"count\":2,\"money\":10.00,\"createdAt\":\"2026-12-10T09:00:00Z\"}";
    }

    private static String secondPayload(int orderId, String userId) {
        return "{\"orderId\":" + orderId + ",\"userId\":\"" + userId + "\",\"commodityCode\":\"P001\","
                + "\"count\":3,\"money\":12.00,\"createdAt\":\"2026-12-10T09:00:00Z\"}";
    }

    private int lotCount(String userId) {
        Integer total = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM point_lot WHERE point_code = ?", Integer.class, userId);
        return total == null ? 0 : total;
    }

    private int lotTotal(String userId) {
        Integer total = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(remaining), 0) FROM point_lot WHERE point_code = ?", Integer.class, userId);
        return total == null ? 0 : total;
    }

    private int balance(String userId) {
        List<Integer> counts = jdbcTemplate.queryForList(
                "SELECT count FROM point_tbl WHERE point_code = ?", Integer.class, userId);
        return counts.isEmpty() ? 0 : counts.get(0);
    }

    private int consumedRows() {
        Integer total = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM athena_consumed_message WHERE consumer = ?", Integer.class, EXPECTED_CONSUMER);
        return total == null ? 0 : total;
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
        for (String script : List.of(readScript("docs/sql/point.sql"), readScript("docs/sql/reliable-message.sql"))) {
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
                throw new IllegalStateException("初始化积分/去重表失败", e);
            }
        }
    }

    private static String stripComments(String sql) {
        return Arrays.stream(sql.split("\n"))
                .filter(line -> !line.trim().startsWith("--"))
                .collect(Collectors.joining("\n"))
                .trim();
    }

    private static String readScript(String relativePath) {
        Path[] candidates = {Path.of(relativePath), Path.of("../../" + relativePath),
                Path.of("../../../" + relativePath)};
        for (Path candidate : candidates) {
            if (Files.exists(candidate)) {
                try {
                    return Files.readString(candidate);
                } catch (IOException e) {
                    throw new IllegalStateException("读取 " + candidate + " 失败", e);
                }
            }
        }
        throw new IllegalStateException("未找到 " + relativePath + "，集成测试无法初始化表结构");
    }
}
