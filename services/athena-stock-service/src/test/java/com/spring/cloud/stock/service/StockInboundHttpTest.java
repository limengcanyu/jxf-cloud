package com.spring.cloud.stock.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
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
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 补货入库的端到端：真实 MySQL + 真实 Tomcat。
 *
 * <p>验的是设计里写死的四件事：首次入库余额与账本一起动、同一个单号重发只加一次、
 * 同一个单号换了商品或数量是 409 且库存不变、商品不存在是 404 而不是凭空建一个商品。
 * 最后一条用例把「补货 + 扣减」两笔账连起来看账链——{@code balance_after} 写错时它最先红。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.profiles.active=dev",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "seata.enabled=false",
        "logging.file.name=target/logs/stock-inbound-http-test.log"
})
class StockInboundHttpTest {

    private static final String PRODUCT = "I-product";

    private static final String OTHER = "I-other";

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
    private JdbcTemplate jdbcTemplate;

    @DynamicPropertySource
    static void overrides(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
    }

    @BeforeEach
    void clean() {
        jdbcTemplate.update("DELETE FROM stock_ledger");
        jdbcTemplate.update("DELETE FROM stock_deduct");
        jdbcTemplate.update("DELETE FROM stock_tbl");
        seed(PRODUCT, 100);
        seed(OTHER, 50);
    }

    @Test
    @DisplayName("补 30：200、applied=true、余额 130，账本恰好一行 IN/+30/130")
    void inboundAddsStockAndLedgerRow() throws Exception {
        HttpResponse<String> response = post("{\"inboundNo\":\"po-1\",\"commodityCode\":\"I-product\",\"count\":30}");

        assertEquals(200, response.statusCode(), response.body());
        JSONObject data = JSON.parseObject(response.body()).getJSONObject("data");
        assertEquals("po-1", data.getString("inboundNo"));
        assertEquals(130, data.getIntValue("balanceAfter"));
        assertTrue(data.getBooleanValue("applied"));
        assertEquals(130, stock(PRODUCT));

        List<String> rows = jdbcTemplate.query(
                "SELECT CONCAT(kind, '|', delta, '|', balance_after, '|', ref_no) FROM stock_ledger"
                        + " WHERE commodity_code = ?", (rs, rowNum) -> rs.getString(1), PRODUCT);
        assertEquals(List.of("IN|30|130|inbound-po-1"), rows, "入库要写且只写一行账，ref_no 带 inbound- 前缀");
    }

    @Test
    @DisplayName("同一个单号重发：200、applied=false、余额仍 130、账本仍一行")
    void replayDoesNotAddTwice() throws Exception {
        post("{\"inboundNo\":\"po-2\",\"commodityCode\":\"I-product\",\"count\":30}");

        HttpResponse<String> response = post("{\"inboundNo\":\"po-2\",\"commodityCode\":\"I-product\",\"count\":30}");

        assertEquals(200, response.statusCode(), response.body());
        JSONObject data = JSON.parseObject(response.body()).getJSONObject("data");
        assertFalse(data.getBooleanValue("applied"));
        assertEquals(130, data.getIntValue("balanceAfter"));
        assertEquals(130, stock(PRODUCT));
        assertEquals(1, ledgerRows(PRODUCT));
    }

    @Test
    @DisplayName("同一个单号换了数量：409，余额不变、不写第二行账")
    void sameNoDifferentCountIsConflict() throws Exception {
        post("{\"inboundNo\":\"po-3\",\"commodityCode\":\"I-product\",\"count\":30}");

        HttpResponse<String> response = post("{\"inboundNo\":\"po-3\",\"commodityCode\":\"I-product\",\"count\":31}");

        assertEquals(409, response.statusCode(), response.body());
        assertEquals("409", JSON.parseObject(response.body()).getString("code"));
        assertEquals(130, stock(PRODUCT));
        assertEquals(1, ledgerRows(PRODUCT));
    }

    @Test
    @DisplayName("同一个单号换了商品：409，两个商品都没动")
    void sameNoDifferentCommodityIsConflict() throws Exception {
        post("{\"inboundNo\":\"po-4\",\"commodityCode\":\"I-product\",\"count\":30}");

        HttpResponse<String> response = post("{\"inboundNo\":\"po-4\",\"commodityCode\":\"I-other\",\"count\":30}");

        assertEquals(409, response.statusCode(), response.body());
        assertEquals(130, stock(PRODUCT));
        assertEquals(50, stock(OTHER));
        assertEquals(0, ledgerRows(OTHER));
    }

    @Test
    @DisplayName("商品不存在：404，不凭空建商品，也不留下账本行")
    void unknownCommodityIsNotFound() throws Exception {
        HttpResponse<String> response = post("{\"inboundNo\":\"po-5\",\"commodityCode\":\"I-nobody\",\"count\":30}");

        assertEquals(404, response.statusCode(), response.body());
        assertTrue(JSON.parseObject(response.body()).getString("message").contains("I-nobody"));
        Integer rows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM stock_ledger WHERE commodity_code = 'I-nobody'", Integer.class);
        assertEquals(0, rows);
        Integer stocks = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM stock_tbl WHERE commodity_code = 'I-nobody'", Integer.class);
        assertEquals(0, stocks);
    }

    @Test
    @DisplayName("参数错：count=0 / count=-1 / 超上限 / 单号为空 / opening- 开头，全部 400 且余额不变")
    void badRequestsAreRejected() throws Exception {
        List<String> bodies = List.of(
                "{\"inboundNo\":\"po-6\",\"commodityCode\":\"I-product\",\"count\":0}",
                "{\"inboundNo\":\"po-6\",\"commodityCode\":\"I-product\",\"count\":-1}",
                "{\"inboundNo\":\"po-6\",\"commodityCode\":\"I-product\",\"count\":1000001}",
                "{\"inboundNo\":\"  \",\"commodityCode\":\"I-product\",\"count\":1}",
                "{\"inboundNo\":\"opening-product\",\"commodityCode\":\"I-product\",\"count\":1}");

        for (String body : bodies) {
            HttpResponse<String> response = post(body);
            assertEquals(400, response.statusCode(), body + " -> " + response.body());
            assertEquals("400", JSON.parseObject(response.body()).getString("code"), body);
        }
        assertEquals(100, stock(PRODUCT));
        assertEquals(0, ledgerRows(PRODUCT));
    }

    @Test
    @DisplayName("补 30 再扣 3：两笔账的相邻差等于各自 delta，余额 127")
    void chainStaysContinuous() throws Exception {
        post("{\"inboundNo\":\"po-7\",\"commodityCode\":\"I-product\",\"count\":30}");
        HttpResponse<String> deduct = CLIENT.send(HttpRequest.newBuilder(URI.create(base() + "/stock/deduct"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"deductNo\":\"order-1\",\"commodityCode\":\"I-product\",\"count\":3}",
                                StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, deduct.statusCode(), deduct.body());

        List<int[]> chain = jdbcTemplate.query(
                "SELECT delta, balance_after FROM stock_ledger WHERE commodity_code = ? ORDER BY id",
                (rs, rowNum) -> new int[]{rs.getInt("delta"), rs.getInt("balance_after")}, PRODUCT);
        assertEquals(2, chain.size());
        assertEquals(30, chain.get(0)[0]);
        assertEquals(130, chain.get(0)[1]);
        assertEquals(-3, chain.get(1)[0]);
        assertEquals(127, chain.get(1)[1]);
        assertEquals(chain.get(0)[1] + chain.get(1)[0], chain.get(1)[1], "相邻两笔的差必须等于后一笔的 delta");
        assertEquals(127, stock(PRODUCT));
    }

    private HttpResponse<String> post(String body) throws IOException, InterruptedException {
        return CLIENT.send(HttpRequest.newBuilder(URI.create(base() + "/stock/inbound"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private String base() {
        return "http://localhost:" + port;
    }

    private void seed(String commodityCode, int count) {
        jdbcTemplate.update("INSERT INTO stock_tbl(commodity_code, count) VALUES (?, ?)", commodityCode, count);
    }

    private int stock(String commodityCode) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT count FROM stock_tbl WHERE commodity_code = ?", Integer.class, commodityCode);
        return count == null ? 0 : count;
    }

    private int ledgerRows(String commodityCode) {
        Integer rows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM stock_ledger WHERE commodity_code = ?", Integer.class, commodityCode);
        return rows == null ? 0 : rows;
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
