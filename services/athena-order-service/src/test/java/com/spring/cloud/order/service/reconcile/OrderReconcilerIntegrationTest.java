package com.spring.cloud.order.service.reconcile;

import com.alibaba.fastjson2.JSONArray;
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
import org.springframework.cloud.circuitbreaker.resilience4j.Resilience4JCircuitBreakerFactory;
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
import java.time.ZonedDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 履约对账真实链路：order-service 完整上下文 + 真 MySQL + JDK HttpServer 冒充库存服务。
 *
 * <p>单元测试里 Feign 是手写桩，验不到「请求怎么发出去、响应怎么解回来」。
 * 这里验的是端到端：{@code GET /order/reconciler} → Feign {@code POST stock/deduct/query}
 * → {@code Result.data} 反序列化成 Map 再 {@code convertValue} 成 record。</p>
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
        "logging.file.name=target/logs/order-reconcile-test.log"
})
class OrderReconcilerIntegrationTest {

    private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();

    private static final AtomicBoolean STOCK_FAILING = new AtomicBoolean(false);

    private static volatile String lastMethod;

    private static volatile String lastPath;

    private static volatile String lastBody;

    /**
     * 桩回的 items；为空数组时等于「一个都没扣」。
     */
    private static volatile String STOCK_ITEMS = "[]";

    private static final HttpServer STOCK = startStockStub();

    /** 桩在响应头里报的名字，自检据此确认应答者是自己。 */
    private static final String STUB_MARK = "order-reconciler";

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
    private OrderReconcileRounds rounds;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        String stubUri = "http://localhost:" + STOCK.getAddress().getPort();
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("stock.service.url", () -> stubUri);
    }

    /**
     * 容器交给 Ryuk 回收：提前 stop 会让已缓存上下文里的连接池一直报错。
     */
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
        // 三个用例共享同一个熔断器实例：不重置的话「库存 500」那条会把熔断打开，后续用例全部短路
        circuitBreakerFactory.getCircuitBreakerRegistry().getAllCircuitBreakers()
                .forEach(CircuitBreaker::reset);
        STOCK_FAILING.set(false);
        STOCK_ITEMS = "[]";
        // 缓存是单例 bean：不清的话上一条用例写的轮次会让这条读到旧结论、根本不去问库存
        rounds.clear();
        lastMethod = null;
        lastPath = null;
        lastBody = null;
    }

    @Test
    @DisplayName("端点走真实 Feign：POST stock/deduct/query，带 order-<id>，库存说扣了就是 0 条")
    void reconcilesThroughRealFeign() throws Exception {
        insertOrder("p1", 1, "STOCK");
        STOCK_ITEMS = "[{\"deductNo\":\"order-1\",\"commodityCode\":\"p1\",\"count\":1,\"ledgered\":true}]";

        HttpResponse<String> response = get("/order/reconciler");

        assertEquals(200, response.statusCode());
        JSONObject body = JSONObject.parseObject(response.body());
        assertEquals("0", body.getString("code"));
        JSONObject view = body.getJSONObject("data");
        assertEquals("LIVE", view.getString("source"), "定时器没开、缓存空着，只能退回现查");
        JSONObject report = view.getJSONObject("report");
        assertEquals(0, report.getIntValue("total"));
        assertEquals(1, report.getIntValue("scanned"));

        assertEquals("POST", lastMethod, "批量查扣减必须是 POST：200 个号拼不进 URL");
        assertEquals("/stock/deduct/query", lastPath);
        JSONArray deductNos = JSONObject.parseObject(lastBody).getJSONArray("deductNos");
        assertEquals(1, deductNos.size());
        assertEquals("order-1", deductNos.getString(0), "幂等键约定必须与下单时写的一致");
    }

    @Test
    @DisplayName("库存说没扣：报 missing-deduct，字段回到报告里")
    void reportsMissingDeductThroughRealFeign() throws Exception {
        insertOrder("p1", 2, "STOCK");
        insertOrder("p2", 1, "STOCK");

        HttpResponse<String> response = get("/order/reconciler");

        assertEquals(200, response.statusCode(), response.body());
        JSONObject report = JSONObject.parseObject(response.body()).getJSONObject("data").getJSONObject("report");
        assertEquals(2, report.getIntValue("total"));
        JSONArray missing = report.getJSONArray("missingDeduct");
        assertEquals(2, missing.size());
        JSONObject first = missing.getJSONObject(0);
        assertEquals("order-2", first.getString("deductNo"), "按 id 倒序扫，最新那笔排前面");
        assertEquals("p2", first.getString("commodityCode"));
    }

    @Test
    @DisplayName("库存 500：端点返回 503，不返回空报告")
    void returns503WhenStockFails() throws Exception {
        insertOrder("p1", 1, "STOCK");
        STOCK_FAILING.set(true);

        HttpResponse<String> response = get("/order/reconciler");

        assertEquals(503, response.statusCode());
        JSONObject body = JSONObject.parseObject(response.body());
        assertEquals("503", body.getString("code"));
        assertTrue(body.getString("message").contains("没有结论"),
                "必须说清这一轮没结论，否则会被当成「一切正常」");
    }

    @Test
    @DisplayName("缓存里有轮次：默认读它，一次都不问库存（告警现场靠这条路保住）")
    void servesCachedRoundWithoutTouchingStock() throws Exception {
        insertOrder("p1", 1, "STOCK");
        rounds.record(new OrderReconcileReport(ZonedDateTime.now(), 1, 1, 1, 20, 0, 3,
                List.of(), List.of(), List.of()), 55);

        HttpResponse<String> response = get("/order/reconciler");

        assertEquals(200, response.statusCode(), response.body());
        JSONObject view = JSONObject.parseObject(response.body()).getJSONObject("data");
        assertEquals("CACHED", view.getString("source"));
        assertEquals(1, view.getIntValue("round"));
        assertEquals(55, view.getLongValue("durationMillis"));
        assertEquals(3, view.getJSONObject("report").getIntValue("total"), "读的是那一轮的结论，不是现在重算的");
        assertNull(lastMethod, "读缓存不该往下游发请求");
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
                lastMethod = exchange.getRequestMethod();
                lastPath = exchange.getRequestURI().getPath();
                lastBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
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

    private static void insertOrder(String commodityCode, int count, String kind) {
        execute("INSERT INTO order_tbl(user_id, commodity_code, count, money, kind) VALUES ('U000001', '"
                + commodityCode + "', " + count + ", " + count * 5 + ", '" + kind + "')");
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
