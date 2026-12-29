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
import java.util.Map;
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
 * 人工调整的端到端：真实 MySQL + 真实 Tomcat。
 *
 * <p>验的是设计里写死的四件事：差额由服务算（调用方只给盘点数）、盘点数与账面一样时一行都不写、
 * 同一个盘点单号重发只调一次、换了目标数是 409 而不是被回放。最后一条把「调整 + 扣减」连起来看账链。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.profiles.active=dev",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "seata.enabled=false",
        "logging.file.name=target/logs/stock-adjust-http-test.log"
})
class StockAdjustHttpTest {

    private static final String PRODUCT = "A-product";

    private static final String OTHER = "A-other";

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
        jdbcTemplate.update("DELETE FROM stock_adjust");
        jdbcTemplate.update("DELETE FROM stock_deduct");
        jdbcTemplate.update("DELETE FROM stock_tbl");
        seed(PRODUCT, 95);
        seed(OTHER, 50);
    }

    @Test
    @DisplayName("账面 95 盘成 93：delta=-2、before=95、after=93，账本与凭据各一行")
    void adjustDownWritesLedgerAndVoucher() throws Exception {
        HttpResponse<String> response = post("{\"adjustNo\":\"st-1\",\"commodityCode\":\"A-product\","
                + "\"targetCount\":93,\"reason\":\"月度盘点，实盘 93\",\"operator\":\"wangwu\"}");

        assertEquals(200, response.statusCode(), response.body());
        JSONObject data = JSON.parseObject(response.body()).getJSONObject("data");
        assertEquals(93, data.getIntValue("targetCount"));
        assertEquals(-2, data.getIntValue("delta"));
        assertEquals(95, data.getIntValue("balanceBefore"));
        assertEquals(93, data.getIntValue("balanceAfter"));
        assertTrue(data.getBooleanValue("applied"));
        assertEquals(93, stock(PRODUCT));

        assertEquals(List.of("ADJUST|-2|93|adjust-st-1"),
                ledgerRows(PRODUCT), "账本要写且只写一行，ref_no 带 adjust- 前缀");

        Map<String, Object> voucher = jdbcTemplate.queryForMap(
                "SELECT target_count, delta, balance_before, balance_after, reason, operator"
                        + " FROM stock_adjust WHERE adjust_no = ?", "st-1");
        assertEquals(93, ((Number) voucher.get("target_count")).intValue());
        assertEquals(-2, ((Number) voucher.get("delta")).intValue());
        assertEquals(95, ((Number) voucher.get("balance_before")).intValue());
        assertEquals(93, ((Number) voucher.get("balance_after")).intValue());
        assertEquals("月度盘点，实盘 93", voucher.get("reason"));
        assertEquals("wangwu", voucher.get("operator"));
    }

    @Test
    @DisplayName("账面 95 盘成 100：delta=+5，库存 100")
    void adjustUpIsPositiveDelta() throws Exception {
        HttpResponse<String> response = post("{\"adjustNo\":\"st-2\",\"commodityCode\":\"A-product\","
                + "\"targetCount\":100,\"reason\":\"盘盈\",\"operator\":\"lisi\"}");

        assertEquals(200, response.statusCode(), response.body());
        JSONObject data = JSON.parseObject(response.body()).getJSONObject("data");
        assertEquals(5, data.getIntValue("delta"));
        assertEquals(100, stock(PRODUCT));
        assertEquals(List.of("ADJUST|5|100|adjust-st-2"), ledgerRows(PRODUCT));
    }

    @Test
    @DisplayName("盘点数与账面一样：applied=false、delta=0，账本与凭据都没有新增行")
    void sameCountWritesNothing() throws Exception {
        HttpResponse<String> response = post("{\"adjustNo\":\"st-3\",\"commodityCode\":\"A-product\","
                + "\"targetCount\":95,\"reason\":\"月度盘点\",\"operator\":\"wangwu\"}");

        assertEquals(200, response.statusCode(), response.body());
        JSONObject data = JSON.parseObject(response.body()).getJSONObject("data");
        assertFalse(data.getBooleanValue("applied"));
        assertEquals(0, data.getIntValue("delta"));
        assertEquals(95, data.getIntValue("balanceAfter"));
        assertEquals(0, ledgerRows(PRODUCT).size(), "delta=0 不该进账本");
        assertEquals(0, voucherRows("st-3"), "「不用调」不该占掉这个盘点单号");
    }

    @Test
    @DisplayName("同一个单号重发同参数：applied=false、返回首次的 before/after，库存不变")
    void replayReturnsFirstResult() throws Exception {
        post("{\"adjustNo\":\"st-4\",\"commodityCode\":\"A-product\",\"targetCount\":93,"
                + "\"reason\":\"月度盘点\",\"operator\":\"wangwu\"}");

        HttpResponse<String> response = post("{\"adjustNo\":\"st-4\",\"commodityCode\":\"A-product\","
                + "\"targetCount\":93,\"reason\":\"月度盘点\",\"operator\":\"wangwu\"}");

        assertEquals(200, response.statusCode(), response.body());
        JSONObject data = JSON.parseObject(response.body()).getJSONObject("data");
        assertFalse(data.getBooleanValue("applied"));
        assertEquals(-2, data.getIntValue("delta"));
        assertEquals(95, data.getIntValue("balanceBefore"));
        assertEquals(93, data.getIntValue("balanceAfter"));
        assertEquals(93, stock(PRODUCT));
        assertEquals(1, ledgerRows(PRODUCT).size());
    }

    @Test
    @DisplayName("同一个单号换了目标数：409，库存不变")
    void sameNoDifferentTargetIsConflict() throws Exception {
        post("{\"adjustNo\":\"st-5\",\"commodityCode\":\"A-product\",\"targetCount\":93,"
                + "\"reason\":\"月度盘点\",\"operator\":\"wangwu\"}");

        HttpResponse<String> response = post("{\"adjustNo\":\"st-5\",\"commodityCode\":\"A-product\","
                + "\"targetCount\":90,\"reason\":\"月度盘点\",\"operator\":\"wangwu\"}");

        assertEquals(409, response.statusCode(), response.body());
        assertEquals("409", JSON.parseObject(response.body()).getString("code"));
        assertEquals(93, stock(PRODUCT));
        assertEquals(1, ledgerRows(PRODUCT).size());
    }

    @Test
    @DisplayName("商品不存在：404，凭据与账本都不留行")
    void unknownCommodityIsNotFound() throws Exception {
        HttpResponse<String> response = post("{\"adjustNo\":\"st-6\",\"commodityCode\":\"A-nobody\","
                + "\"targetCount\":10,\"reason\":\"月度盘点\",\"operator\":\"wangwu\"}");

        assertEquals(404, response.statusCode(), response.body());
        assertEquals(0, voucherRows("st-6"));
        Integer ledger = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM stock_ledger WHERE commodity_code = 'A-nobody'", Integer.class);
        assertEquals(0, ledger);
    }

    @Test
    @DisplayName("参数错：reason/operator 空、targetCount=-1、超上限、单号空，全部 400 且库存不变")
    void badRequestsAreRejected() throws Exception {
        List<String> bodies = List.of(
                "{\"adjustNo\":\"st-7\",\"commodityCode\":\"A-product\",\"targetCount\":93,"
                        + "\"reason\":\"  \",\"operator\":\"wangwu\"}",
                "{\"adjustNo\":\"st-7\",\"commodityCode\":\"A-product\",\"targetCount\":93,"
                        + "\"reason\":\"盘点\",\"operator\":\" \"}",
                "{\"adjustNo\":\"st-7\",\"commodityCode\":\"A-product\",\"targetCount\":-1,"
                        + "\"reason\":\"盘点\",\"operator\":\"wangwu\"}",
                "{\"adjustNo\":\"st-7\",\"commodityCode\":\"A-product\",\"targetCount\":1000001,"
                        + "\"reason\":\"盘点\",\"operator\":\"wangwu\"}",
                "{\"adjustNo\":\"  \",\"commodityCode\":\"A-product\",\"targetCount\":93,"
                        + "\"reason\":\"盘点\",\"operator\":\"wangwu\"}");

        for (String body : bodies) {
            HttpResponse<String> response = post(body);
            assertEquals(400, response.statusCode(), body + " -> " + response.body());
            assertEquals("400", JSON.parseObject(response.body()).getString("code"), body);
        }
        assertEquals(95, stock(PRODUCT));
        assertEquals(0, ledgerRows(PRODUCT).size());
        assertEquals(0, voucherRows("st-7"));
    }

    @Test
    @DisplayName("调成 93 再扣 3：两笔账相邻差等于各自 delta（93 → 90）")
    void chainStaysContinuousAfterAdjust() throws Exception {
        post("{\"adjustNo\":\"st-8\",\"commodityCode\":\"A-product\",\"targetCount\":93,"
                + "\"reason\":\"月度盘点\",\"operator\":\"wangwu\"}");
        HttpResponse<String> deduct = CLIENT.send(HttpRequest.newBuilder(URI.create(base() + "/stock/deduct"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"deductNo\":\"order-8\",\"commodityCode\":\"A-product\",\"count\":3}",
                                StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, deduct.statusCode(), deduct.body());

        List<int[]> chain = jdbcTemplate.query(
                "SELECT delta, balance_after FROM stock_ledger WHERE commodity_code = ? ORDER BY id",
                (rs, rowNum) -> new int[]{rs.getInt("delta"), rs.getInt("balance_after")}, PRODUCT);
        assertEquals(2, chain.size());
        assertEquals(-2, chain.get(0)[0]);
        assertEquals(93, chain.get(0)[1]);
        assertEquals(-3, chain.get(1)[0]);
        assertEquals(90, chain.get(1)[1]);
        assertEquals(chain.get(0)[1] + chain.get(1)[0], chain.get(1)[1]);
        assertEquals(90, stock(PRODUCT));
    }

    private HttpResponse<String> post(String body) throws IOException, InterruptedException {
        return CLIENT.send(HttpRequest.newBuilder(URI.create(base() + "/stock/adjust"))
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

    private List<String> ledgerRows(String commodityCode) {
        return jdbcTemplate.query("SELECT CONCAT(kind, '|', delta, '|', balance_after, '|', ref_no)"
                        + " FROM stock_ledger WHERE commodity_code = ? ORDER BY id",
                (rs, rowNum) -> rs.getString(1), commodityCode);
    }

    private int voucherRows(String adjustNo) {
        Integer rows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM stock_adjust WHERE adjust_no = ?", Integer.class, adjustNo);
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
