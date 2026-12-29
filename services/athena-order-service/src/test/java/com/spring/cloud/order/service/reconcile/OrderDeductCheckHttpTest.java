package com.spring.cloud.order.service.reconcile;

import com.alibaba.fastjson2.JSONObject;
import com.spring.cloud.order.support.StockStubProbe;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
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
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 单张单扣减体检的真实链路：order-service 完整上下文 + 真 MySQL + JDK HttpServer 冒充库存服务。
 *
 * <p>验的是「结论对不对」与「该不该问库存」两件事：<b>积分腿与历史单必须一次都不往库存发请求</b>
 * （拿一个库存侧根本不会有的号去问，然后把它判成「没扣」，就是误报）；库存查不动时必须 503，
 * 不能给一个看起来像结论的答案。</p>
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
        "athena.order.reconcile.enabled=false",
        "logging.file.name=target/logs/order-deduct-check-test.log"
})
class OrderDeductCheckHttpTest {

    private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();

    private static final AtomicBoolean STOCK_FAILING = new AtomicBoolean(false);

    /**
     * 桩收到过几次请求。用来证明「不归库存管的单没问库存」。
     */
    private static final AtomicInteger STOCK_CALLS = new AtomicInteger();

    private static volatile String STOCK_ITEMS = "[]";

    private static final HttpServer STOCK = startStockStub();

    /** 桩在响应头里报的名字，自检据此确认应答者是自己。 */
    private static final String STUB_MARK = "order-deduct-check";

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

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        String stubUri = "http://localhost:" + STOCK.getAddress().getPort();
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("stock.service.url", () -> stubUri);
    }

    @AfterAll
    static void stopStub() {
        STOCK.stop(0);
    }

    @Autowired
    private Environment env;

    @BeforeEach
    void setUp() {
        StockStubProbe.assertOurs(env.getProperty("stock.service.url"), STOCK, STUB_MARK, "/stock/deduct/query");
        execute("DELETE FROM order_tbl");
        execute("ALTER TABLE order_tbl AUTO_INCREMENT = 1");
        // 熔断器是单例：不重置的话「库存 500」那条会把熔断打开，后续用例全部短路
        circuitBreakerFactory.getCircuitBreakerRegistry().getAllCircuitBreakers()
                .forEach(CircuitBreaker::reset);
        STOCK_FAILING.set(false);
        STOCK_ITEMS = "[]";
        STOCK_CALLS.set(0);
    }

    @Test
    @DisplayName("库存说扣了、数量对、账本也记了：DEDUCTED，键是 order-<id>")
    void reportsDeducted() throws Exception {
        int orderId = insertOrder("p1", 3, "STOCK");
        STOCK_ITEMS = item(orderId, "p1", 3, true);

        HttpResponse<String> response = get("/order/" + orderId + "/deduct");

        assertEquals(200, response.statusCode(), response.body());
        JSONObject data = JSONObject.parseObject(response.body()).getJSONObject("data");
        assertEquals(orderId, data.getIntValue("orderId"));
        assertEquals("order-" + orderId, data.getString("deductNo"));
        assertEquals("p1", data.getString("commodityCode"));
        assertEquals(3, data.getIntValue("orderCount"));
        assertEquals("DEDUCTED", data.getString("status"));
        assertEquals(3, data.getIntValue("stockCount"));
        assertTrue(data.getBooleanValue("ledgered"));
        assertEquals(1, STOCK_CALLS.get(), "这一单只该问一次库存");
    }

    @Test
    @DisplayName("库存侧没这一号：MISSING_DEDUCT，stockCount 与 ledgered 为 null")
    void reportsMissingDeduct() throws Exception {
        int orderId = insertOrder("p1", 2, "STOCK");

        HttpResponse<String> response = get("/order/" + orderId + "/deduct");

        assertEquals(200, response.statusCode(), response.body());
        JSONObject data = JSONObject.parseObject(response.body()).getJSONObject("data");
        assertEquals("MISSING_DEDUCT", data.getString("status"));
        assertNull(data.get("stockCount"));
        assertNull(data.get("ledgered"));
    }

    @Test
    @DisplayName("有号但数量不同：COUNT_MISMATCH，把库存侧的数字带出来")
    void reportsCountMismatch() throws Exception {
        int orderId = insertOrder("p1", 3, "STOCK");
        STOCK_ITEMS = item(orderId, "p1", 2, true);

        HttpResponse<String> response = get("/order/" + orderId + "/deduct");

        JSONObject data = JSONObject.parseObject(response.body()).getJSONObject("data");
        assertEquals("COUNT_MISMATCH", data.getString("status"), response.body());
        assertEquals(3, data.getIntValue("orderCount"));
        assertEquals(2, data.getIntValue("stockCount"));
    }

    @Test
    @DisplayName("数量对但账本没记：NOT_LEDGERED")
    void reportsNotLedgered() throws Exception {
        int orderId = insertOrder("p1", 3, "STOCK");
        STOCK_ITEMS = item(orderId, "p1", 3, false);

        HttpResponse<String> response = get("/order/" + orderId + "/deduct");

        JSONObject data = JSONObject.parseObject(response.body()).getJSONObject("data");
        assertEquals("NOT_LEDGERED", data.getString("status"), response.body());
        assertEquals(3, data.getIntValue("stockCount"));
    }

    @Test
    @DisplayName("积分腿与历史单不判、也不问库存：NOT_STOCK_ORDER / UNKNOWN_KIND，桩一次没被调到")
    void skipsNonStockOrders() throws Exception {
        int pointOrder = insertOrder("p1", 1, "POINT");
        int legacyOrder = insertOrder("p1", 1, null);

        JSONObject point = JSONObject.parseObject(get("/order/" + pointOrder + "/deduct").body())
                .getJSONObject("data");
        JSONObject legacy = JSONObject.parseObject(get("/order/" + legacyOrder + "/deduct").body())
                .getJSONObject("data");

        assertEquals("NOT_STOCK_ORDER", point.getString("status"));
        assertEquals("UNKNOWN_KIND", legacy.getString("status"));
        assertNull(point.get("stockCount"));
        assertNull(legacy.get("ledgered"));
        assertEquals(0, STOCK_CALLS.get(), "不归库存管的单，一个请求都不该往库存发");
    }

    @Test
    @DisplayName("订单不存在 404；id 不是数字 400；库存查不动 503 且不给结论")
    void rejectsBadInputAndDownstream() throws Exception {
        HttpResponse<String> notFound = get("/order/9999/deduct");
        assertEquals(404, notFound.statusCode(), notFound.body());
        assertEquals("404", JSONObject.parseObject(notFound.body()).getString("code"));

        HttpResponse<String> badId = get("/order/abc/deduct");
        assertEquals(400, badId.statusCode(), badId.body());
        assertEquals("400", JSONObject.parseObject(badId.body()).getString("code"));

        int orderId = insertOrder("p1", 1, "STOCK");
        STOCK_FAILING.set(true);
        HttpResponse<String> down = get("/order/" + orderId + "/deduct");
        assertEquals(503, down.statusCode(), down.body());
        assertTrue(JSONObject.parseObject(down.body()).getString("message").contains("没有结论"),
                "必须说清这一单没结论，否则会被当成「扣了」");
    }

    private static String item(int orderId, String commodityCode, int count, boolean ledgered) {
        return "[{\"deductNo\":\"order-" + orderId + "\",\"commodityCode\":\"" + commodityCode
                + "\",\"count\":" + count + ",\"ledgered\":" + ledgered + "}]";
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        URI uri = URI.create("http://localhost:" + port + path);
        HttpRequest request = HttpRequest.newBuilder(uri).GET().build();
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

    private static HttpServer startStockStub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
            server.createContext("/stock/deduct/query", exchange -> {
                STOCK_CALLS.incrementAndGet();
                // 请求体读完再回，避免连接被提前关掉
                exchange.getRequestBody().readAllBytes();
                if (STOCK_FAILING.get()) {
                    respond(exchange, 500, "{\"code\":\"500\",\"message\":\"stock down\"}");
                    return;
                }
                respond(exchange, 200, "{\"code\":\"0\",\"message\":\"ok\",\"data\":{\"items\":" + STOCK_ITEMS + "}}");
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException("启动库存桩失败", e);
        }
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
                exchange.getResponseHeaders().add(StockStubProbe.MARK_HEADER, STUB_MARK);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static int insertOrder(String commodityCode, int count, String kind) {
        String kindSql = kind == null ? "NULL" : "'" + kind + "'";
        execute("INSERT INTO order_tbl(user_id, commodity_code, count, money, kind) VALUES ('U000001', '"
                + commodityCode + "', " + count + ", " + count * 5 + ", " + kindSql + ")");
        return lastId();
    }

    private static int lastId() {
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(),
                MYSQL.getPassword());
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT MAX(id) FROM order_tbl")) {
            rs.next();
            return rs.getInt(1);
        } catch (SQLException e) {
            throw new IllegalStateException("取订单 id 失败", e);
        }
    }

    private static void execute(String sql) {
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(),
                MYSQL.getPassword());
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException e) {
            throw new IllegalStateException("执行 SQL 失败：" + sql, e);
        }
    }

    private static void initSchema() {
        String schema = readScript("docs/sql/order.sql");
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(),
                MYSQL.getPassword());
             Statement statement = connection.createStatement()) {
            for (String rawSql : schema.split(";")) {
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
        throw new IllegalStateException("未找到 " + relativePath);
    }
}
