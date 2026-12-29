package com.spring.cloud.order.service;

import com.alibaba.fastjson2.JSONObject;
import com.spring.cloud.order.support.StockStubProbe;
import com.sun.net.httpserver.HttpServer;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 端到端：HTTP 下单 → 订单与 outbox 同事务落库 → 后台调度投递 → 真实 Kafka 里出现 order.created。
 * <p>
 * 用的是「真实 MySQL + 真实 Kafka + 库存桩」，断言的是 Kafka 里那条消息本身，而不是「代码调用了 send」。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.profiles.active=dev",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "seata.enabled=false",
        "athena.reliable-message.dispatch-interval=300ms",
        "logging.file.name=target/logs/order-kafka-test.log"
})
class OrderCreatedKafkaIntegrationTest {

    private static final String TOPIC = "order.created";

    private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();

    private static final HttpServer STOCK = startStockStub();

    /** 桩在响应头里报的名字，自检据此确认应答者是自己。 */
    private static final String STUB_MARK = "order-created-kafka";

    private static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withDatabaseName("seata_order")
            .withUsername("test")
            .withPassword("test")
            .withUrlParam("connectTimeout", "5000")
            .withUrlParam("socketTimeout", "60000");

    /**
     * 启动上限放宽到 3 分钟：本机同时跑 MySQL 与业务容器时，KRaft 从 RECOVERY 到 RUNNING 偶尔会超过默认的 120 秒。
     */
    private static final KafkaContainer KAFKA =
            new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.1"))
                    .withLabel("io.jxf.project", "jxf-cloud")
                    .withStartupTimeout(Duration.ofMinutes(3))
                    .withEnv("KAFKA_HEAP_OPTS", "-Xmx512m -Xms256m");

    static {
        MYSQL.start();
        KAFKA.start();
        initSchema();
        createTopic();
    }

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("stock.service.url", () -> "http://localhost:" + STOCK.getAddress().getPort());
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
    }

    @Autowired
    private Environment env;

    /** 先把「配置里的库存地址」与本类的桩对上，再跑业务用例：打错桩只会得到 503，看不出为什么。 */
    @BeforeEach
    void selfCheckStub() {
        StockStubProbe.assertOurs(env.getProperty("stock.service.url"), STOCK, STUB_MARK, "/stock/deduct");
    }

    /**
     * 容器交给 Testcontainers 的 Ryuk 在 JVM 退出时回收，理由同上：提前 stop 会污染已缓存的上下文。
     */
    @AfterAll
    static void stopStub() {
        STOCK.stop(0);
    }

    @Test
    @DisplayName("下单成功 → outbox 投递为 SENT → Kafka 里的 order.created 与订单一致")
    void publishesOrderCreatedEvent() throws Exception {
        HttpResponse<String> response = placeOrder();
        assertEquals(200, response.statusCode());
        assertEquals("0", JSONObject.parseObject(response.body()).getString("code"));

        int orderId = latestOrderId();
        String messageId = "order-created:" + orderId;
        assertEquals("SENT", awaitOutboxStatus(messageId, Duration.ofSeconds(30)));

        ConsumerRecord<String, String> record = awaitKafkaRecord(messageId, Duration.ofSeconds(30));
        assertNotNull(record, "Kafka 里应该出现 " + messageId);
        assertEquals(messageId, record.key());
        assertEquals(messageId, new String(record.headers()
                .lastHeader("athena-message-id").value(), StandardCharsets.UTF_8));

        JSONObject event = JSONObject.parseObject(record.value());
        assertEquals(orderId, event.getIntValue("orderId"));
        assertEquals("U000042", event.getString("userId"));
        assertEquals("product-42", event.getString("commodityCode"));
        assertEquals(2, event.getIntValue("count"));
        assertEquals(0, event.getBigDecimal("money").compareTo(new java.math.BigDecimal("10")));
        assertNull(event.getString("status"), "事件里不该夹带整单内部状态");
    }

    private HttpResponse<String> placeOrder() throws IOException, InterruptedException {
        URI uri = URI.create("http://localhost:" + port + "/order/placeOrder");
        String body = "{\"requestNo\":\"R-KAFKA\",\"userId\":\"U000042\","
                + "\"commodityCode\":\"product-42\",\"count\":2}";
        HttpRequest request = HttpRequest.newBuilder(uri)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        for (int attempt = 1; ; attempt++) {
            try {
                return HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            } catch (java.net.ConnectException e) {
                if (attempt >= 30) {
                    throw new IllegalStateException("调用订单服务失败", e);
                }
                Thread.sleep(200L);
            }
        }
    }

    private int latestOrderId() {
        return queryInt("SELECT MAX(id) FROM order_tbl");
    }

    private String awaitOutboxStatus(String messageId, Duration timeout) throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        String status = null;
        while (Instant.now().isBefore(deadline)) {
            List<String> rows = queryStrings(
                    "SELECT status FROM athena_outbox_message WHERE message_id = ?", messageId);
            if (!rows.isEmpty()) {
                status = rows.get(0);
                if ("SENT".equals(status)) {
                    return status;
                }
            }
            Thread.sleep(200L);
        }
        return status == null ? "MISSING" : status;
    }

    private ConsumerRecord<String, String> awaitKafkaRecord(String expectedKey, Duration timeout) {
        Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "it-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(List.of(TOPIC));
            Instant deadline = Instant.now().plus(timeout);
            while (Instant.now().isBefore(deadline)) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(500));
                for (ConsumerRecord<String, String> record : records) {
                    if (expectedKey.equals(record.key())) {
                        return record;
                    }
                }
            }
            return null;
        }
    }

    private static int queryInt(String sql) {
        try (Connection connection = connect(); Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {
            resultSet.next();
            return resultSet.getInt(1);
        } catch (SQLException e) {
            throw new IllegalStateException("执行 SQL 失败：" + sql, e);
        }
    }

    private static List<String> queryStrings(String sql, String parameter) {
        List<String> values = new ArrayList<>();
        try (Connection connection = connect();
             var prepared = connection.prepareStatement(sql)) {
            prepared.setString(1, parameter);
            try (ResultSet resultSet = prepared.executeQuery()) {
                while (resultSet.next()) {
                    values.add(resultSet.getString(1));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("执行 SQL 失败：" + sql, e);
        }
        return values;
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }

    private static void initSchema() {
        executeScript(readSchemaScript("docs/sql/order.sql"));
        executeScript(readSchemaScript("docs/sql/reliable-message.sql"));
    }

    private static void executeScript(String script) {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            for (String rawSql : script.split(";")) {
                String sql = rawSql.lines()
                        .filter(line -> !line.trim().startsWith("--"))
                        .reduce("", (left, right) -> left + "\n" + right)
                        .trim();
                if (!sql.isEmpty()) {
                    statement.execute(sql);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("初始化表结构失败", e);
        }
    }

    private static String readSchemaScript(String relativePath) {
        Path[] candidates = {Path.of(relativePath), Path.of("../" + relativePath),
                Path.of("../../" + relativePath)};
        for (Path candidate : candidates) {
            if (Files.exists(candidate)) {
                try {
                    return Files.readString(candidate);
                } catch (IOException e) {
                    throw new IllegalStateException("读取 " + candidate + " 失败", e);
                }
            }
        }
        throw new IllegalStateException("未找到 " + relativePath);
    }

    private static void createTopic() {
        Map<String, Object> props = Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        try (Admin admin = Admin.create(props)) {
            admin.createTopics(List.of(new NewTopic(TOPIC, 1, (short) 1))).all().get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("创建测试 topic 失败", e);
        }
    }

    private static HttpServer startStockStub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
            server.createContext("/stock/deduct", exchange -> {
                byte[] bytes = "{\"code\":\"0\",\"message\":\"ok\",\"data\":true}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.getResponseHeaders().add(StockStubProbe.MARK_HEADER, STUB_MARK);
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException("启动库存桩服务失败", e);
        }
    }
}
