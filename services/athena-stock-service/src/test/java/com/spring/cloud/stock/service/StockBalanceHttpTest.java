package com.spring.cloud.stock.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.spring.cloud.stock.service.dto.StockDeductRequest;
import com.spring.cloud.stock.service.service.StockService;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 单商品余额读口的端到端：真实 MySQL + 真实 Tomcat。
 *
 * <p>验的是三件设计里写死的事：现货与账本同数时 {@code consistent=true} 且 {@code lastLedgerId}
 * 指向那一笔；只有存量行、没有账本时 {@code ledgerBalance=null} + {@code false} 且仍是 200
 * （不能拿 0 冒充）；商品不存在是 404（不能拿 {@code count=0} 冒充「有这个商品但没货」）。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.profiles.active=dev",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "seata.enabled=false",
        "logging.file.name=target/logs/stock-balance-http-test.log"
})
class StockBalanceHttpTest {

    private static final String PRODUCT = "B-product";

    private static final String LEGACY = "B-legacy";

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
    }

    @Test
    @DisplayName("开账 100 扣 3 之后：count 与账本都是 97，consistent=true，lastLedgerId 指向那一笔")
    void reportsStockAndLedgerTogether() throws Exception {
        seed(PRODUCT, 100);
        stockService.deduct(new StockDeductRequest("B-1", PRODUCT, 3));

        HttpResponse<String> response = get(PRODUCT);
        assertEquals(200, response.statusCode(), response.body());
        JSONObject data = JSON.parseObject(response.body()).getJSONObject("data");
        assertEquals(PRODUCT, data.getString("commodityCode"));
        assertEquals(97, data.getIntValue("count"));
        assertEquals(97, data.getIntValue("ledgerBalance"));
        assertTrue(data.getBooleanValue("consistent"));
        assertNotNull(data.getLong("lastLedgerId"));
        assertNotNull(data.getString("lastChangedAt"));
        assertEquals(ledgerId(PRODUCT), data.getLong("lastLedgerId").longValue(),
                "lastLedgerId 必须指向账本最新那一笔");
    }

    @Test
    @DisplayName("只有存量行、没有账本：ledgerBalance=null、consistent=false，仍是 200")
    void noLedgerStillAnswers() throws Exception {
        seed(LEGACY, 5);

        HttpResponse<String> response = get(LEGACY);
        assertEquals(200, response.statusCode(), response.body());
        JSONObject data = JSON.parseObject(response.body()).getJSONObject("data");
        assertEquals(5, data.getIntValue("count"));
        assertNull(data.get("ledgerBalance"), "没有账本要给 null，不能拿 0 冒充");
        assertFalse(data.getBooleanValue("consistent"));
        assertNull(data.get("lastLedgerId"));
        assertNull(data.get("lastChangedAt"));
    }

    @Test
    @DisplayName("商品不存在返回 404，不拿 count=0 冒充")
    void unknownCommodityIsNotFound() throws Exception {
        HttpResponse<String> response = get("B-nobody");
        assertEquals(404, response.statusCode(), response.body());
        JSONObject body = JSON.parseObject(response.body());
        assertEquals("404", body.getString("code"));
        assertTrue(body.getString("message").contains("B-nobody"), body.getString("message"));
    }

    private HttpResponse<String> get(String commodityCode) throws IOException, InterruptedException {
        return CLIENT.send(HttpRequest.newBuilder(
                        URI.create(base() + "/stock/balance?commodityCode="
                                + java.net.URLEncoder.encode(commodityCode, StandardCharsets.UTF_8)))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private String base() {
        return "http://localhost:" + port;
    }

    private void seed(String commodityCode, int count) {
        jdbcTemplate.update("INSERT INTO stock_tbl(commodity_code, count) VALUES (?, ?)", commodityCode, count);
    }

    private Long ledgerId(String commodityCode) {
        return jdbcTemplate.queryForObject(
                "SELECT MAX(id) FROM stock_ledger WHERE commodity_code = ?", Long.class, commodityCode);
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
