package com.spring.cloud.point.service.controller;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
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
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 批次查询端到端：真实 MySQL + 真实 Tomcat，直接往 point_lot 里种三种批次
 * （已过期未清、未来到期、永久），断言的是接口真正吐出的顺序与汇总口径。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.profiles.active=dev",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "seata.enabled=false",
        "logging.file.name=target/logs/point-lot-query-test.log"
})
class PointLotQueryIntegrationTest {

    private static final String ACCOUNT = "U-lot-query";

    private static final DateTimeFormatter TIME_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    /**
     * 相对当前时间取，避免这个用例变成「过了某天就红」的时间炸弹。
     */
    private static final String FUTURE_EXPIRE_AT = LocalDateTime.now().plusDays(30).format(TIME_FORMATTER);

    private static final String PAST_EXPIRE_AT = LocalDateTime.now().minusDays(1).format(TIME_FORMATTER);

    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withDatabaseName("seata_point")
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
        jdbcTemplate.update("DELETE FROM point_flow");
        jdbcTemplate.update("DELETE FROM point_tbl");
        jdbcTemplate.update("DELETE FROM point_lot");
    }

    @Test
    @DisplayName("默认只返回可用批次，排序与扣减顺序一致，永久批次排最后")
    void returnsAvailableLotsInFifoOrder() throws Exception {
        seedLots();

        JSONObject data = get("/point/lot?pointCode=" + ACCOUNT).getJSONObject("data");

        assertEquals(ACCOUNT, data.getString("pointCode"));
        assertEquals(90, data.getIntValue("balance"));
        assertEquals(90, data.getIntValue("lotTotal"));
        assertEquals(70, data.getIntValue("availableTotal"));
        assertEquals(2, data.getIntValue("availableLots"));
        assertEquals(20, data.getIntValue("expiredRemaining"), "过期未清的批次应计入 expiredRemaining");
        assertEquals(FUTURE_EXPIRE_AT, data.getString("nextExpireAt"));

        JSONArray lots = data.getJSONArray("lots");
        assertEquals(2, lots.size(), "已过期批次默认不返回");
        assertEquals(List.of("order-created:2", "point-backfill:U-lot"), messageIds(lots));

        JSONObject first = lots.getJSONObject(0);
        assertEquals(30, first.getIntValue("count"));
        assertEquals(30, first.getIntValue("remaining"));
        assertEquals(FUTURE_EXPIRE_AT, first.getString("expireAt"));
        assertFalse(first.getBooleanValue("expired"));
        assertTrue(first.getString("createdAt").matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3}"));

        assertNull(lots.getJSONObject(1).getString("expireAt"), "永久批次没有到期时间");
    }

    @Test
    @DisplayName("includeExpired=true 才带上已过期未清的批次，且按到期时间排在前面")
    void includesExpiredWhenAsked() throws Exception {
        seedLots();

        JSONObject data = get("/point/lot?pointCode=" + ACCOUNT + "&includeExpired=true").getJSONObject("data");

        JSONArray lots = data.getJSONArray("lots");
        assertEquals(3, lots.size());
        assertEquals(List.of("order-created:1", "order-created:2", "point-backfill:U-lot"), messageIds(lots));
        assertTrue(lots.getJSONObject(0).getBooleanValue("expired"));
        assertEquals(PAST_EXPIRE_AT, lots.getJSONObject(0).getString("expireAt"));
        assertFalse(lots.getJSONObject(1).getBooleanValue("expired"));
    }

    @Test
    @DisplayName("limit 只截明细，不影响汇总里的批次数")
    void limitOnlyTruncatesDetail() throws Exception {
        seedLots();

        JSONObject data = get("/point/lot?pointCode=" + ACCOUNT + "&limit=1").getJSONObject("data");

        JSONArray lots = data.getJSONArray("lots");
        assertEquals(1, lots.size());
        assertEquals("order-created:2", lots.getJSONObject(0).getString("messageId"));
        assertEquals(2, data.getIntValue("availableLots"));
        assertEquals(70, data.getIntValue("availableTotal"));
    }

    @Test
    @DisplayName("账户没有批次时返回零值而不是 404")
    void returnsZerosForUnknownAccount() throws Exception {
        JSONObject data = get("/point/lot?pointCode=U-nobody").getJSONObject("data");

        assertEquals(0, data.getIntValue("balance"));
        assertEquals(0, data.getIntValue("lotTotal"));
        assertEquals(0, data.getIntValue("availableTotal"));
        assertEquals(0, data.getIntValue("availableLots"));
        assertEquals(0, data.getIntValue("expiredRemaining"));
        assertNull(data.getString("nextExpireAt"));
        assertEquals(0, data.getJSONArray("lots").size());
    }

    @Test
    @DisplayName("非法参数返回 400，且响应体仍是 Result")
    void rejectsInvalidParameters() throws Exception {
        HttpResponse<String> missing = send("/point/lot");
        assertEquals(400, missing.statusCode());
        assertEquals("400", JSON.parseObject(missing.body()).getString("code"));

        HttpResponse<String> badLimit = send("/point/lot?pointCode=" + ACCOUNT + "&limit=0");
        assertEquals(400, badLimit.statusCode());
        assertEquals("400", JSON.parseObject(badLimit.body()).getString("code"));

        HttpResponse<String> tooLong = send("/point/lot?pointCode=" + "x".repeat(65));
        assertEquals(400, tooLong.statusCode());
    }

    private void seedLots() {
        jdbcTemplate.update("INSERT INTO point_tbl(point_code, count) VALUES (?, ?)", ACCOUNT, 90);
        jdbcTemplate.update("""
                INSERT INTO point_lot(point_code, message_id, count, remaining, expire_at, created_at)
                VALUES (?, ?, ?, ?, ?, NOW(3))""", ACCOUNT, "order-created:1", 20, 20,
                PAST_EXPIRE_AT);
        jdbcTemplate.update("""
                INSERT INTO point_lot(point_code, message_id, count, remaining, expire_at, created_at)
                VALUES (?, ?, ?, ?, ?, NOW(3))""", ACCOUNT, "order-created:2", 30, 30,
                FUTURE_EXPIRE_AT);
        jdbcTemplate.update("""
                INSERT INTO point_lot(point_code, message_id, count, remaining, expire_at, created_at)
                VALUES (?, ?, ?, ?, NULL, NOW(3))""", ACCOUNT, "point-backfill:U-lot", 90, 40);
    }

    private static List<String> messageIds(JSONArray lots) {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < lots.size(); i++) {
            ids.add(lots.getJSONObject(i).getString("messageId"));
        }
        return ids;
    }

    private JSONObject get(String path) throws Exception {
        HttpResponse<String> response = send(path);
        assertEquals(200, response.statusCode(), response.body());
        return JSON.parseObject(response.body());
    }

    private HttpResponse<String> send(String path) throws IOException, InterruptedException {
        return CLIENT.send(HttpRequest.newBuilder(URI.create(base() + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private String base() {
        return "http://localhost:" + port;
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
