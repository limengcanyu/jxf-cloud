package com.spring.cloud.order.service;

import com.alibaba.fastjson2.JSONObject;
import com.spring.cloud.order.support.StockStubProbe;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 下单入口幂等：同一个 {@code requestNo} 无论重发多少次，都只有一笔订单、只打一次库存。
 *
 * <p>真实 MySQL + 真实 Tomcat + JDK HttpServer 冒充库存服务：这里要验的正是「HTTP 层重发」，
 * 用 mock 顶替 Feign 就测不到桩上被打了几次。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.profiles.active=dev",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "seata.enabled=false",
        "athena.reliable-message.enabled=false",
        "athena.order.event.enabled=false",
        "logging.file.name=target/logs/order-idempotent-test.log"
})
class OrderRequestIdempotentIntegrationTest {

    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    private static final AtomicInteger STOCK_HITS = new AtomicInteger();

    private static final AtomicBoolean STOCK_REJECTING = new AtomicBoolean(false);

    /** 桩在响应头里报的名字，自检据此确认应答者是自己。 */
    private static final String STUB_MARK = "order-request-idempotent";

    private static final List<String> STOCK_BODIES = new ArrayList<>();

    private static final HttpServer STOCK = startStockStub();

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

    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.core.env.Environment env;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("stock.service.url", () -> "http://localhost:" + STOCK.getAddress().getPort());
    }

    @AfterAll
    static void stopStub() {
        STOCK.stop(0);
    }

    @BeforeEach
    void clean() throws Exception {
        STOCK_REJECTING.set(false);
        StockStubProbe.assertOurs(env.getProperty("stock.service.url"), STOCK, STUB_MARK, "/stock/deduct");
        execute("DELETE FROM order_tbl");
        execute("DELETE FROM order_request");
        // 自检本身会打一次桩，归零必须放在它之后
        STOCK_HITS.set(0);
        synchronized (STOCK_BODIES) {
            STOCK_BODIES.clear();
        }
    }

    @Test
    @DisplayName("首次下单：200、duplicated=false、占号行回填 order_id、库存只打一次")
    void placesOrderOnce() throws Exception {
        JSONObject data = place("R-1", "U1", "product-1", 2);

        assertFalse(data.getBooleanValue("duplicated"));
        assertEquals(2, data.getIntValue("count"));
        assertEquals(0, data.getBigDecimal("money").compareTo(new java.math.BigDecimal("10")));
        assertEquals(1, countOf("SELECT COUNT(*) FROM order_tbl"));
        assertEquals(1, STOCK_HITS.get());

        int orderId = data.getIntValue("orderId");
        assertEquals(orderId, queryInt("SELECT order_id FROM order_request WHERE request_no = 'R-1'"));
        assertEquals("order-" + orderId, lastStockBody().getString("deductNo"));
    }

    @Test
    @DisplayName("同号重发：返回原订单且 duplicated=true，订单不增、库存不再扣")
    void replaysSameRequestNo() throws Exception {
        JSONObject first = place("R-2", "U1", "product-1", 1);
        JSONObject second = place("R-2", "U1", "product-1", 1);

        assertFalse(first.getBooleanValue("duplicated"));
        assertTrue(second.getBooleanValue("duplicated"), "第二次必须是幂等重放");
        assertEquals(first.getIntValue("orderId"), second.getIntValue("orderId"));
        assertEquals(1, countOf("SELECT COUNT(*) FROM order_tbl"));
        assertEquals(1, STOCK_HITS.get(), "重发不能再扣一次库存");
    }

    @Test
    @DisplayName("同号换了参数：409 并把请求挡回去，不拿旧单当成功；换回原参数还能重放")
    void rejectsReusedRequestNo() throws Exception {
        JSONObject first = place("R-7", "U1", "product-1", 1);

        HttpResponse<String> reused = post("{\"requestNo\":\"R-7\",\"userId\":\"U1\","
                + "\"commodityCode\":\"product-1\",\"count\":3}");
        assertEquals(409, reused.statusCode(), reused.body());
        assertTrue(reused.body().contains("同一个 requestNo"), reused.body());
        assertEquals(1, countOf("SELECT COUNT(*) FROM order_tbl"), "换了参数也不能再落一单");
        assertEquals(1, STOCK_HITS.get(), "更不能去扣库存");

        HttpResponse<String> otherCommodity = post("{\"requestNo\":\"R-7\",\"userId\":\"U1\","
                + "\"commodityCode\":\"product-2\",\"count\":1}");
        assertEquals(409, otherCommodity.statusCode(), otherCommodity.body());
        assertEquals(1, countOf("SELECT COUNT(*) FROM order_tbl"));

        JSONObject replay = place("R-7", "U1", "product-1", 1);
        assertTrue(replay.getBooleanValue("duplicated"), "参数一致时仍是重放，键没被这次冲突污染");
        assertEquals(first.getIntValue("orderId"), replay.getIntValue("orderId"));
        assertEquals(1, STOCK_HITS.get());
    }

    @Test
    @DisplayName("并发同号：两个线程同时提交，只落一笔订单、库存只扣一次")
    void concurrentSameRequestNoPlacesOnce() throws Exception {
        List<Integer> statuses = runConcurrently(List.of(
                () -> placeStatus("R-3", "U1", "product-1", 1),
                () -> placeStatus("R-3", "U1", "product-1", 1)));

        assertEquals(List.of(200, 200), statuses, statuses.toString());
        assertEquals(1, countOf("SELECT COUNT(*) FROM order_tbl"));
        assertEquals(1, STOCK_HITS.get(), "并发同号也只能扣一次");
    }

    @Test
    @DisplayName("库存不足：503、订单与占号行都不留；恢复后同号可重试成功")
    void insufficientStockDoesNotBurnRequestNo() throws Exception {
        STOCK_REJECTING.set(true);

        HttpResponse<String> rejected = post("{\"requestNo\":\"R-4\",\"userId\":\"U1\","
                + "\"commodityCode\":\"product-1\",\"count\":9}");
        assertEquals(503, rejected.statusCode(), rejected.body());
        assertEquals(0, countOf("SELECT COUNT(*) FROM order_tbl"));
        assertEquals(0, countOf("SELECT COUNT(*) FROM order_request"), "409 会回滚事务，占号行不能留下");

        STOCK_REJECTING.set(false);
        JSONObject retried = place("R-4", "U1", "product-1", 9);

        assertFalse(retried.getBooleanValue("duplicated"), "上一次没成功，这次应该是全新的下单");
        assertEquals(1, countOf("SELECT COUNT(*) FROM order_tbl"));
    }

    @Test
    @DisplayName("参数矩阵：requestNo 缺失/空白/超长、userId 空白、count=0 一律 400 且不落任何行")
    void rejectsInvalidRequests() throws Exception {
        assertEquals(400, post("{\"userId\":\"U1\",\"commodityCode\":\"p\",\"count\":1}").statusCode());
        assertEquals(400, post("{\"requestNo\":\"   \",\"userId\":\"U1\",\"commodityCode\":\"p\","
                + "\"count\":1}").statusCode());
        assertEquals(400, post("{\"requestNo\":\"" + "x".repeat(65) + "\",\"userId\":\"U1\","
                + "\"commodityCode\":\"p\",\"count\":1}").statusCode());
        assertEquals(400, post("{\"requestNo\":\"R-5\",\"userId\":\"  \",\"commodityCode\":\"p\","
                + "\"count\":1}").statusCode());
        assertEquals(400, post("{\"requestNo\":\"R-6\",\"userId\":\"U1\",\"commodityCode\":\""
                + "x".repeat(65) + "\",\"count\":1}").statusCode());
        assertEquals(400, post("{\"requestNo\":\"R-5\",\"userId\":\"U1\",\"commodityCode\":\"p\","
                + "\"count\":0}").statusCode());

        assertEquals(0, countOf("SELECT COUNT(*) FROM order_tbl"));
        assertEquals(0, countOf("SELECT COUNT(*) FROM order_request"));
        assertEquals(0, STOCK_HITS.get());
    }

    @Test
    @DisplayName("老 GET /order/placeOrder 已删除：405，不产生订单")
    void legacyGetIsGone() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/order/placeOrder?userId=U1&commodityCode=p1&count=1"))
                .GET().build();

        assertEquals(405, CLIENT.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
        assertEquals(0, countOf("SELECT COUNT(*) FROM order_tbl"));
    }

    private JSONObject place(String requestNo, String userId, String commodityCode, int count) throws Exception {
        HttpResponse<String> response = post("{\"requestNo\":\"" + requestNo + "\",\"userId\":\"" + userId
                + "\",\"commodityCode\":\"" + commodityCode + "\",\"count\":" + count + "}");
        assertEquals(200, response.statusCode(), response.body());
        JSONObject body = JSONObject.parseObject(response.body());
        assertEquals("0", body.getString("code"));
        return body.getJSONObject("data");
    }

    private int placeStatus(String requestNo, String userId, String commodityCode, int count) throws Exception {
        return post("{\"requestNo\":\"" + requestNo + "\",\"userId\":\"" + userId
                + "\",\"commodityCode\":\"" + commodityCode + "\",\"count\":" + count + "}").statusCode();
    }

    private HttpResponse<String> post(String json) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/order/placeOrder"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static JSONObject lastStockBody() {
        synchronized (STOCK_BODIES) {
            return JSONObject.parseObject(STOCK_BODIES.get(STOCK_BODIES.size() - 1));
        }
    }

    private static List<Integer> runConcurrently(List<Callable<Integer>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        CyclicBarrier barrier = new CyclicBarrier(tasks.size());
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (Callable<Integer> task : tasks) {
                futures.add(pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return task.call();
                }));
            }
            List<Integer> results = new ArrayList<>();
            for (Future<Integer> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private static int countOf(String sql) {
        return queryInt(sql);
    }

    private static int queryInt(String sql) {
        try (Connection connection = connection();
             Statement statement = connection.createStatement()) {
            var resultSet = statement.executeQuery(sql);
            resultSet.next();
            return resultSet.getInt(1);
        } catch (SQLException e) {
            throw new IllegalStateException("查询失败：" + sql, e);
        }
    }

    private static void execute(String sql) {
        try (Connection connection = connection();
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException e) {
            throw new IllegalStateException("执行失败：" + sql, e);
        }
    }

    private static Connection connection() throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }

    private static void initSchema() {
        String script = readSchemaScript();
        try (Connection connection = connection();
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
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                synchronized (STOCK_BODIES) {
                    STOCK_BODIES.add(body);
                }
                boolean rejecting = STOCK_REJECTING.get();
                byte[] bytes = (rejecting
                        ? "{\"code\":\"409\",\"message\":\"库存不足，当前 1，需要 9\"}"
                        : "{\"code\":\"0\",\"message\":\"ok\",\"data\":{\"applied\":true,\"remaining\":10}}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.getResponseHeaders().add(StockStubProbe.MARK_HEADER, STUB_MARK);
                exchange.sendResponseHeaders(rejecting ? 409 : 200, bytes.length);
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
