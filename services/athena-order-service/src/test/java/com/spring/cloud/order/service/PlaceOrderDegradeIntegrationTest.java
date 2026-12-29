package com.spring.cloud.order.service;

import com.alibaba.fastjson2.JSONObject;
import com.spring.cloud.order.service.metrics.OrderRejectionMetrics;
import com.spring.cloud.order.support.StockStubProbe;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.circuitbreaker.resilience4j.Resilience4JCircuitBreakerFactory;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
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
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实链路测试：order-service 完整上下文 + 真实 MySQL + JDK HttpServer 冒充库存服务。
 * <p>
 * 验证熔断接在真实 Feign 调用上：下游 500 连续两次后熔断打开，第三次不再请求下游，
 * 接口返回 503 统一 Result，订单事务跟着回滚。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.profiles.active=dev",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "seata.enabled=false",
        "spring.cloud.openfeign.circuitbreaker.enabled=true",
        "athena.circuitbreaker.minimum-number-of-calls=2",
        "athena.reliable-message.enabled=false",
        "athena.order.event.enabled=false",
        "athena.circuitbreaker.sliding-window-size=4",
        "logging.file.name=target/logs/order-degrade-test.log"
})
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PlaceOrderDegradeIntegrationTest {

    private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();

    private static final AtomicBoolean STOCK_FAILING = new AtomicBoolean(false);

    private static final AtomicInteger STOCK_HITS = new AtomicInteger();

    /** 桩收到的最后一次请求，用来断言订单服务真的走 POST 且带上了幂等键。 */
    private static volatile String lastMethod;

    private static volatile String lastBody;

    private static final HttpServer STOCK = startStockStub();

    /** 桩在响应头里报的名字，自检据此确认应答者是自己。 */
    private static final String STUB_MARK = "order-place-degrade";

    private static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withDatabaseName("seata_order")
            .withUsername("test")
            .withPassword("test")
            .withUrlParam("connectTimeout", "5000")
            .withUrlParam("socketTimeout", "60000");

    static {
        MYSQL.start();
        initSchema();
    }

    @LocalServerPort
    private int port;

    @Autowired
    private Resilience4JCircuitBreakerFactory circuitBreakerFactory;

    @Autowired
    private MeterRegistry meterRegistry;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        String stubUri = "http://localhost:" + STOCK.getAddress().getPort();
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("stock.service.url", () -> stubUri);
    }

    @Autowired
    private Environment env;

    /** 先把「配置里的库存地址」与本类的桩对上，再跑业务用例：打错桩只会得到 503，看不出为什么。 */
    @BeforeEach
    void selfCheckStub() {
        STOCK_FAILING.set(false);
        StockStubProbe.assertOurs(env.getProperty("stock.service.url"), STOCK, STUB_MARK, "/stock/deduct");
    }

    /**
     * 容器交给 Testcontainers 的 Ryuk 在 JVM 退出时回收：提前 stop 容器会让已缓存上下文里的
     * 连接池一直报 Communications link failure，日志噪音盖住真正的失败。
     */
    @AfterAll
    static void stopStub() {
        STOCK.stop(0);
    }

    @Test
    @Order(1)
    @DisplayName("库存正常时下单成功，订单落库")
    void placeOrderSucceedsWhenDownstreamHealthy() throws Exception {
        resetCircuitBreakers();
        STOCK_FAILING.set(false);

        HttpResponse<String> response = placeOrder();

        assertEquals(200, response.statusCode());
        assertEquals("0", JSONObject.parseObject(response.body()).getString("code"));
        assertEquals(1, orderCount());

        assertEquals("POST", lastMethod, "带幂等键的扣减必须走 POST");
        JSONObject command = JSONObject.parseObject(lastBody);
        assertEquals("order-" + maxOrderId(), command.getString("deductNo"), "幂等键必须用订单主键");
        assertEquals("p1", command.getString("commodityCode"));
        assertEquals(1, command.getIntValue("count"));
    }

    @Test
    @Order(2)
    @DisplayName("库存连续失败后熔断打开：返回 503、不再打下游、订单回滚")
    void circuitOpensAndOrderRollsBack() throws Exception {
        resetCircuitBreakers();
        STOCK_FAILING.set(true);
        int hitsBefore = STOCK_HITS.get();
        int ordersBefore = orderCount();
        double rejectedBefore = rejectionCount(OrderRejectionMetrics.DOWNSTREAM_UNAVAILABLE);

        HttpResponse<String> first = placeOrder();
        HttpResponse<String> second = placeOrder();
        HttpResponse<String> third = placeOrder();

        assertEquals(503, first.statusCode());
        assertEquals("503", JSONObject.parseObject(first.body()).getString("code"));
        assertEquals(503, second.statusCode());
        assertEquals(503, third.statusCode());
        assertEquals("下游服务已熔断，请稍后重试", JSONObject.parseObject(third.body()).getString("message"));

        assertEquals(2, STOCK_HITS.get() - hitsBefore, "熔断打开后不应继续请求下游");
        assertEquals(ordersBefore, orderCount(), "降级时订单事务必须回滚");
        assertEquals(rejectedBefore + 3, rejectionCount(OrderRejectionMetrics.DOWNSTREAM_UNAVAILABLE),
                "三次失败（两次 500、一次熔断降级）都要记 downstream-unavailable");
        assertTrue(JSONObject.parseObject(first.body()).getString("message").contains("下游服务"));
    }

    private double rejectionCount(String reason) {
        var counter = meterRegistry.find(OrderRejectionMetrics.NAME).tag("reason", reason).counter();
        return counter == null ? 0.0 : counter.count();
    }

    /**
     * 两个用例共享同一个熔断器实例，重置后才能各自从 CLOSED 起步统计窗口。
     */
    private void resetCircuitBreakers() {
        circuitBreakerFactory.getCircuitBreakerRegistry().getAllCircuitBreakers().forEach(CircuitBreaker::reset);
    }

    private HttpResponse<String> placeOrder() throws IOException, InterruptedException {
        URI uri = URI.create("http://localhost:" + port + "/order/placeOrder");
        String body = "{\"requestNo\":\"R-" + java.util.UUID.randomUUID() + "\","
                + "\"userId\":\"U000001\",\"commodityCode\":\"p1\",\"count\":1}";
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

    private static int maxOrderId() {
        return queryInt("SELECT COALESCE(MAX(id), 0) FROM order_tbl");
    }

    private static int orderCount() {
        return queryInt("SELECT COUNT(*) FROM order_tbl");
    }

    private static int queryInt(String sql) {
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(),
                MYSQL.getPassword())) {
            try (Statement statement = connection.createStatement()) {
                var resultSet = statement.executeQuery(sql);
                resultSet.next();
                return resultSet.getInt(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询订单表失败", e);
        }
    }

    private static void initSchema() {
        String script = readSchemaScript();
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(),
                MYSQL.getPassword());
             Statement statement = connection.createStatement()) {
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
            throw new IllegalStateException("初始化订单表失败", e);
        }
    }

    private static String readSchemaScript() {
        Path[] candidates = {Path.of("docs/sql/order.sql"), Path.of("../docs/sql/order.sql"),
                Path.of("../../docs/sql/order.sql")};
        for (Path candidate : candidates) {
            if (Files.exists(candidate)) {
                try {
                    return Files.readString(candidate);
                } catch (IOException e) {
                    throw new IllegalStateException("读取 " + candidate + " 失败", e);
                }
            }
        }
        throw new IllegalStateException("未找到 docs/sql/order.sql");
    }

    private static HttpServer startStockStub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
            server.createContext("/stock/deduct", exchange -> {
                STOCK_HITS.incrementAndGet();
                lastMethod = exchange.getRequestMethod();
                lastBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                int status = STOCK_FAILING.get() ? 500 : 200;
                byte[] bytes = (STOCK_FAILING.get()
                        ? "{\"code\":\"500\",\"message\":\"库存服务内部错误\"}"
                        : "{\"code\":\"0\",\"message\":\"ok\",\"data\":true}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.getResponseHeaders().add(StockStubProbe.MARK_HEADER, STUB_MARK);
                exchange.sendResponseHeaders(status, bytes.length);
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
