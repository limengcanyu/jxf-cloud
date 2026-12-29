package com.spring.cloud.stock.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.stock.service.dto.StockDeductRequest;
import com.spring.cloud.stock.service.dto.StockDeductResult;
import com.spring.cloud.stock.service.metrics.StockDeductAppliedMetrics;
import com.spring.cloud.stock.service.metrics.StockDeductRejectionMetrics;
import com.spring.cloud.stock.service.service.StockService;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 库存扣减的真实行为：真实 MySQL + 真实 Tomcat。
 *
 * <p>重点不是「能扣」，而是三件以前做不到的事：并发不丢更新、扣不成负数、错参数与不存在的商品
 * 各自返回 400/404/409 而不是 500。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.profiles.active=dev",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "seata.enabled=false",
        "logging.file.name=target/logs/stock-deduct-test.log"
})
class StockDeductIntegrationTest {

    private static final String PRODUCT = "product-1";

    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withDatabaseName("seata_stock")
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
    private StockService stockService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private MeterRegistry meterRegistry;

    @DynamicPropertySource
    static void overrides(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
    }

    @BeforeEach
    void clean() {
        jdbcTemplate.update("DELETE FROM stock_ledger");
        jdbcTemplate.update("DELETE FROM stock_tbl");
        jdbcTemplate.update("DELETE FROM stock_deduct");
    }

    @Test
    @DisplayName("扣减成功，库存按数量减少")
    void deductsStock() {
        seed(PRODUCT, 100);
        double before = applied(StockDeductAppliedMetrics.APPLIED);

        stockService.deduct(new StockDeductRequest("T-basic", PRODUCT, 30));

        assertEquals(70, stock());
        // 真扣了要能看见：面板的「扣减结果构成」靠这条，而不是靠 200 响应数
        assertEquals(before + 1, applied(StockDeductAppliedMetrics.APPLIED), 1e-9);
    }

    @Test
    @DisplayName("库存恰好扣光")
    void deductsExactlyToZero() {
        seed(PRODUCT, 10);

        stockService.deduct(new StockDeductRequest("T-zero", PRODUCT, 10));

        assertEquals(0, stock());
    }

    @Test
    @DisplayName("库存不足返回 409，且一行都不改")
    void rejectsInsufficientStock() {
        seed(PRODUCT, 5);

        double before = rejected(StockDeductRejectionMetrics.INSUFFICIENT);
        double notFoundBefore = rejected(StockDeductRejectionMetrics.NOT_FOUND);
        ApiException exception = assertThrows(ApiException.class, () -> stockService.deduct(new StockDeductRequest("T-insufficient", PRODUCT, 6)));

        assertEquals(HttpStatus.CONFLICT, exception.getStatus());
        assertTrue(exception.getMessage().contains("当前 5"));
        assertEquals(5, stock());
        // 计数在真实容器里要能加上：证明 bean 装配与 Micrometer 接线都对，纯 Mockito 测不到这一层
        assertEquals(before + 1, rejected(StockDeductRejectionMetrics.INSUFFICIENT), 1e-9);
        assertEquals(notFoundBefore, rejected(StockDeductRejectionMetrics.NOT_FOUND), 1e-9);
    }

    @Test
    @DisplayName("商品不存在返回 404，不是 500")
    void rejectsUnknownCommodity() {
        double before = rejected(StockDeductRejectionMetrics.NOT_FOUND);
        ApiException exception = assertThrows(ApiException.class, () -> stockService.deduct(new StockDeductRequest("T-missing", "product-x", 1)));

        assertEquals(HttpStatus.NOT_FOUND, exception.getStatus());
        assertEquals(before + 1, rejected(StockDeductRejectionMetrics.NOT_FOUND), 1e-9);
    }

    @Test
    @DisplayName("参数非法一律 400：缺参、0、负数、空白、超长都不碰数据库")
    void rejectsInvalidParameters() {
        seed(PRODUCT, 10);

        assertEquals(HttpStatus.BAD_REQUEST, statusOf(null, 1));
        assertEquals(HttpStatus.BAD_REQUEST, statusOf(PRODUCT, null));
        assertEquals(HttpStatus.BAD_REQUEST, statusOf(PRODUCT, 0));
        assertEquals(HttpStatus.BAD_REQUEST, statusOf(PRODUCT, -5));
        assertEquals(HttpStatus.BAD_REQUEST, statusOf("   ", 1));
        assertEquals(HttpStatus.BAD_REQUEST, statusOf("x".repeat(65), 1));
        assertEquals(10, stock(), "参数校验失败不该改动库存");
    }

    @Test
    @DisplayName("并发扣减不丢更新：库存 10、两笔各扣 6，只有一笔成功，剩 4")
    void survivesConcurrentDeducts() throws Exception {
        seed(PRODUCT, 10);

        List<String> results = runConcurrently(List.of(
                () -> deductQuietly("T-conc-1", 6),
                () -> deductQuietly("T-conc-2", 6)));

        assertEquals(1, results.stream().filter("ok" ::equals).count(), results.toString());
        assertEquals(1, results.stream().filter("conflict" ::equals).count(), results.toString());
        assertEquals(4, stock(), "两次都读到 10 各自写回 4 的丢失更新会让这里变成 4 以外的值");
    }

    @Test
    @DisplayName("数据库 CHECK 兜底：直接写成负数会被拒绝")
    void databaseRejectsNegativeStock() {
        seed(PRODUCT, 1);

        assertThrows(Exception.class,
                () -> jdbcTemplate.update("UPDATE stock_tbl SET count = -1 WHERE commodity_code = ?", PRODUCT));
        assertEquals(1, stock());
    }

    @Test
    @DisplayName("HTTP：成功返回 Result data=true，失败返回 400/404/409")
    void httpStatusCodes() throws Exception {
        seed(PRODUCT, 5);

        JSONObject ok = postDeduct("T-http-ok", PRODUCT, 2);
        assertEquals("0", ok.getString("code"));
        assertTrue(ok.getJSONObject("data").getBooleanValue("applied"));

        assertEquals(400, post("/stock/deduct", body("T-http-zero", PRODUCT, 0)).statusCode());
        assertEquals(404, post("/stock/deduct", body("T-http-miss", "product-x", 1)).statusCode());
        assertEquals(409, post("/stock/deduct", body("T-http-over", PRODUCT, 99)).statusCode());
        assertEquals(3, stock());
    }

    @Test
    @DisplayName("同一 deductNo 重复提交只扣一次，第二次 applied=false")
    void sameDeductNoOnlyAppliesOnce() throws Exception {
        seed(PRODUCT, 100);

        double appliedBefore = applied(StockDeductAppliedMetrics.APPLIED);
        double skippedBefore = applied(StockDeductAppliedMetrics.SKIPPED);

        JSONObject first = postDeduct("D-1", PRODUCT, 3);
        JSONObject second = postDeduct("D-1", PRODUCT, 3);

        assertTrue(first.getJSONObject("data").getBooleanValue("applied"));
        assertEquals(97, first.getJSONObject("data").getIntValue("remaining"));
        assertFalse(second.getJSONObject("data").getBooleanValue("applied"), "第二次应该是幂等命中");
        assertEquals(appliedBefore + 1, applied(StockDeductAppliedMetrics.APPLIED), 1e-9, "只有第一次算真扣");
        assertEquals(skippedBefore + 1, applied(StockDeductAppliedMetrics.SKIPPED), 1e-9, "第二次算幂等命中");
        assertEquals(97, second.getJSONObject("data").getIntValue("remaining"));
        assertEquals(97, stock());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM stock_deduct WHERE deduct_no = 'D-1'", Integer.class));
    }

    @Test
    @DisplayName("同一个 deductNo 换了商品或数量：409、库存不动、凭证不改；换回原参数仍是重放")
    void rejectsReusedDeductNo() throws Exception {
        seed(PRODUCT, 100);
        seed("product-3", 50);
        double reusedBefore = rejected(StockDeductRejectionMetrics.DEDUCT_NO_REUSED);
        double skippedBefore = applied(StockDeductAppliedMetrics.SKIPPED);

        assertTrue(postDeduct("D-reuse", PRODUCT, 30).getJSONObject("data").getBooleanValue("applied"));
        assertEquals(70, stock());

        assertFalse(stockService.deduct(new StockDeductRequest("D-reuse", PRODUCT, 30)).applied(),
                "同参重放仍是幂等命中");
        assertEquals(skippedBefore + 1, applied(StockDeductAppliedMetrics.SKIPPED), 1e-9);

        // 换商品、改数量：都是 409，两件商品的库存都不许动
        assertEquals(409, post("/stock/deduct", body("D-reuse", "product-3", 30)).statusCode());
        assertEquals(409, post("/stock/deduct", body("D-reuse", PRODUCT, 31)).statusCode());
        assertEquals(70, stock());
        assertEquals(50, stockOf("product-3"));
        assertEquals(reusedBefore + 2, rejected(StockDeductRejectionMetrics.DEDUCT_NO_REUSED), 1e-9);
        assertEquals(skippedBefore + 1, applied(StockDeductAppliedMetrics.SKIPPED), 1e-9,
                "键复用是拒绝，不能混进「幂等命中」");
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM stock_deduct WHERE deduct_no = 'D-reuse'", Integer.class));

        // 换回原参数：还是那条凭证，仍是重放
        JSONObject again = postDeduct("D-reuse", PRODUCT, 30);
        assertFalse(again.getJSONObject("data").getBooleanValue("applied"), "凭证没被这次冲突污染");
        assertEquals(70, stock());
    }

    @Test
    @DisplayName("并发同号只扣一次：两个线程同时提交同一个 deductNo")
    void concurrentSameDeductNoAppliesOnce() throws Exception {
        seed(PRODUCT, 100);

        List<String> results = runConcurrently(List.of(
                () -> deductIdempotently("D-concurrent", PRODUCT, 30),
                () -> deductIdempotently("D-concurrent", PRODUCT, 30)));

        assertEquals(1, results.stream().filter("applied" ::equals).count(), results.toString());
        assertEquals(1, results.stream().filter("duplicate" ::equals).count(), results.toString());
        assertEquals(70, stock());
    }

    @Test
    @DisplayName("库存不足时不留幂等记录：补货后同一个 deductNo 还能重试成功")
    void insufficientDoesNotBurnDeductNo() throws Exception {
        seed(PRODUCT, 2);

        assertEquals(409, post("/stock/deduct", body("D-retry", PRODUCT, 5)).statusCode());
        assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM stock_deduct", Integer.class),
                "409 会回滚事务，幂等记录不能留下");
        assertEquals(2, stock());

        jdbcTemplate.update("UPDATE stock_tbl SET count = 10 WHERE commodity_code = ?", PRODUCT);
        JSONObject retry = postDeduct("D-retry", PRODUCT, 5);

        assertTrue(retry.getJSONObject("data").getBooleanValue("applied"));
        assertEquals(5, stock());
    }

    @Test
    @DisplayName("deductNo 缺失、空白、超长一律 400")
    void rejectsInvalidDeductNo() throws Exception {
        seed(PRODUCT, 10);

        assertEquals(400, post("/stock/deduct", body(null, PRODUCT, 1)).statusCode());
        assertEquals(400, post("/stock/deduct", body("   ", PRODUCT, 1)).statusCode());
        assertEquals(400, post("/stock/deduct", body("x".repeat(65), PRODUCT, 1)).statusCode());
        assertEquals(10, stock());
    }

    @Test
    @DisplayName("老 GET 路径已删除：GET 拿 405，库存不动")
    void legacyGetIsGone() throws Exception {
        seed(PRODUCT, 10);

        assertEquals(405, send("/stock/deduct?commodityCode=" + PRODUCT + "&count=4").statusCode());
        assertEquals(10, stock(), "405 说明请求根本没进业务方法");
        assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM stock_deduct", Integer.class));
    }

    private String deductIdempotently(String deductNo, String commodityCode, int count) {
        StockDeductResult result = stockService.deduct(new StockDeductRequest(deductNo, commodityCode, count));
        return result.applied() ? "applied" : "duplicate";
    }

    private JSONObject postDeduct(String deductNo, String commodityCode, int count) throws Exception {
        HttpResponse<String> response = post("/stock/deduct", body(deductNo, commodityCode, count));
        assertEquals(200, response.statusCode(), response.body());
        return JSON.parseObject(response.body());
    }

    private static String body(String deductNo, String commodityCode, Integer count) {
        java.util.Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("deductNo", deductNo);
        payload.put("commodityCode", commodityCode);
        payload.put("count", count);
        return JSON.toJSONString(payload);
    }

    private HttpResponse<String> post(String path, String json) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private String deductQuietly(String deductNo, int count) {
        try {
            stockService.deduct(new StockDeductRequest(deductNo, PRODUCT, count));
            return "ok";
        } catch (ApiException e) {
            return e.getStatus() == HttpStatus.CONFLICT ? "conflict" : "other";
        }
    }

    private static List<String> runConcurrently(List<Callable<String>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        CyclicBarrier barrier = new CyclicBarrier(tasks.size());
        try {
            List<Future<String>> futures = new ArrayList<>();
            for (Callable<String> task : tasks) {
                futures.add(pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return task.call();
                }));
            }
            List<String> results = new ArrayList<>();
            for (Future<String> future : futures) {
                results.add(future.get(10, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private HttpStatus statusOf(String commodityCode, Integer count) {
        return assertThrows(ApiException.class,
                () -> stockService.deduct(new StockDeductRequest("T-param", commodityCode, count))).getStatus();
    }

    /**
     * 某个 applied 标签的累计次数；series 还没建出来时是 0。
     */
    private double applied(String flag) {
        var counter = meterRegistry.find(StockDeductAppliedMetrics.NAME).tag("applied", flag).counter();
        return counter == null ? 0.0 : counter.count();
    }

    /**
     * 某个 reason 的累计拒绝次数；series 还没建出来时是 0。
     */
    private double rejected(String reason) {
        var counter = meterRegistry.find(StockDeductRejectionMetrics.NAME).tag("reason", reason).counter();
        return counter == null ? 0.0 : counter.count();
    }

    private void seed(String commodityCode, int count) {
        jdbcTemplate.update("INSERT INTO stock_tbl(commodity_code, count) VALUES (?, ?)", commodityCode, count);
    }

    private int stock() {
        return stockOf(PRODUCT);
    }

    private int stockOf(String commodityCode) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT count FROM stock_tbl WHERE commodity_code = ?", Integer.class, commodityCode);
        return count == null ? -1 : count;
    }

    private HttpResponse<String> send(String path) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static void initSchema() {
        String schema = readScript("docs/sql/stock.sql");
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(),
                MYSQL.getPassword());
             Statement statement = connection.createStatement()) {
            for (String rawSql : schema.split(";")) {
                String sql = Arrays.stream(rawSql.split("\n"))
                        .filter(line -> !line.trim().startsWith("--"))
                        .collect(Collectors.joining("\n"))
                        .trim();
                if (!sql.isEmpty()) {
                    statement.execute(sql);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("初始化库存表失败", e);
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
