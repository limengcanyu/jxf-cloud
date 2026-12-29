package com.spring.cloud.point.service.adjust;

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
 * 调账接口端到端：真实 MySQL + 真实 Tomcat。断言 HTTP 状态、{@code Result} 形状，
 * 以及「调账后流水里能看到这一笔」——这是对账恢复的前提。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.profiles.active=dev",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "seata.enabled=false",
        "athena.point.adjust.enabled=true",
        "logging.file.name=target/logs/point-adjust-http-test.log"
})
class PointAdjustHttpTest {

    private static final String ACCOUNT = "U-adjust-http";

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
        jdbcTemplate.update("DELETE FROM point_idempotency_conflict");
        jdbcTemplate.update("DELETE FROM point_adjust");
        jdbcTemplate.update("DELETE FROM point_flow");
        jdbcTemplate.update("DELETE FROM point_tbl");
        jdbcTemplate.update("DELETE FROM point_lot");
    }

    @Test
    @DisplayName("调账成功返回 200，且流水里能看到这一笔")
    void appliesAndShowsInFlow() throws Exception {
        HttpResponse<String> response = post(body("H-1", 50, "COMPENSATE", "对账差异调整", "rock"));
        assertEquals(200, response.statusCode(), response.body());

        JSONObject data = JSON.parseObject(response.body()).getJSONObject("data");
        assertTrue(data.getBooleanValue("applied"));
        assertEquals(0, data.getIntValue("balanceBefore"));
        assertEquals(50, data.getIntValue("balanceAfter"));

        JSONObject flow = getFlow();
        assertEquals(50, flow.getIntValue("balance"));
        JSONObject latest = flow.getJSONArray("flows").getJSONObject(0);
        assertEquals("point-adjust:H-1", latest.getString("messageId"));
        assertEquals(50, latest.getIntValue("count"));
    }

    @Test
    @DisplayName("同号重试返回 200 + applied=false，余额只变一次")
    void duplicateReturnsSameResult() throws Exception {
        JSONObject first = JSON.parseObject(post(body("H-2", 30, "COMPENSATE", "r", "rock")).body()).getJSONObject("data");
        HttpResponse<String> retry = post(body("H-2", 30, "COMPENSATE", "r", "rock"));
        assertEquals(200, retry.statusCode());

        JSONObject second = JSON.parseObject(retry.body()).getJSONObject("data");
        assertFalse(second.getBooleanValue("applied"));
        assertEquals(first.getIntValue("balanceAfter"), second.getIntValue("balanceAfter"));
        assertEquals(30, getFlow().getIntValue("balance"));
        assertEquals(1, getFlow().getJSONArray("flows").size());
    }

    @Test
    @DisplayName("同号换了账户返回 409，换回原参数仍是 200 + applied=false")
    void rejectsReusedAdjustNo() throws Exception {
        assertEquals(200, post(body("H-6", 30, "COMPENSATE", "r", "rock")).statusCode());

        String otherAccount = JSON.toJSONString(Map.of("adjustNo", "H-6", "pointCode", "U-other", "count", 30,
                "mode", "COMPENSATE", "reason", "r", "operator", "rock"));
        HttpResponse<String> reused = post(otherAccount);
        assertEquals(409, reused.statusCode(), reused.body());
        assertEquals("409", JSON.parseObject(reused.body()).getString("code"));

        HttpResponse<String> retry = post(body("H-6", 30, "COMPENSATE", "r", "rock"));
        assertEquals(200, retry.statusCode());
        assertFalse(JSON.parseObject(retry.body()).getJSONObject("data").getBooleanValue("applied"));
        assertEquals(30, getFlow().getIntValue("balance"));
        assertEquals(1, getFlow().getJSONArray("flows").size());
    }

    @Test
    @DisplayName("换账户 409 之后，按 bizKey 一步查到那一行")
    void findsConflictByBizKeyOverHttp() throws Exception {
        assertEquals(200, post(body("H-9", 15, "COMPENSATE", "r", "rock")).statusCode());
        String reusedNine = JSON.toJSONString(Map.of("adjustNo", "H-9", "pointCode", "U-other",
                "count", 15, "mode", "COMPENSATE", "reason", "r", "operator", "rock"));
        assertEquals(409, post(reusedNine).statusCode());
        // 另造一条别的钥匙的冲突，确认过滤真的生效
        assertEquals(200, post(body("H-10", 20, "COMPENSATE", "r", "rock")).statusCode());
        String reusedTen = JSON.toJSONString(Map.of("adjustNo", "H-10", "pointCode", "U-other",
                "count", 20, "mode", "COMPENSATE", "reason", "r", "operator", "rock"));
        assertEquals(409, post(reusedTen).statusCode());

        HttpResponse<String> response = CLIENT.send(HttpRequest.newBuilder(
                        URI.create(base() + "/point/idempotency-conflict?bizKey=H-9")).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, response.statusCode(), response.body());
        JSONObject data = JSON.parseObject(response.body()).getJSONObject("data");
        assertFalse(data.getBooleanValue("hasMore"));
        assertEquals(1, data.getJSONArray("conflicts").size());
        assertEquals("H-9", data.getJSONArray("conflicts").getJSONObject(0).getString("bizKey"));
    }

    @Test
    @DisplayName("换账户 409 之后，冲突明细能在 /point/idempotency-conflict 查到")
    void recordsConflictVisibleThroughEndpoint() throws Exception {
        assertEquals(200, post(body("H-8", 30, "COMPENSATE", "r", "rock")).statusCode());
        String otherAccount = JSON.toJSONString(Map.of("adjustNo", "H-8", "pointCode", "U-other",
                "count", 30, "mode", "COMPENSATE", "reason", "r", "operator", "rock"));
        assertEquals(409, post(otherAccount).statusCode());

        HttpResponse<String> response = CLIENT.send(HttpRequest.newBuilder(
                        URI.create(base() + "/point/idempotency-conflict?kind=ADJUST")).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, response.statusCode(), response.body());
        JSONObject data = JSON.parseObject(response.body()).getJSONObject("data");
        assertFalse(data.getBooleanValue("hasMore"));
        assertEquals(1, data.getJSONArray("conflicts").size());
        JSONObject conflict = data.getJSONArray("conflicts").getJSONObject(0);
        assertEquals("H-8", conflict.getString("bizKey"));
        assertEquals(ACCOUNT, conflict.getString("expectedCode"));
        assertEquals(30, conflict.getIntValue("expectedCount"));
        assertEquals("U-other", conflict.getString("actualCode"));
        assertEquals(30, conflict.getIntValue("actualCount"));
    }

    @Test
    @DisplayName("同号换了模式返回 409")
    void rejectsReusedAdjustNoWithOtherMode() throws Exception {
        assertEquals(200, post(body("H-7", 30, "COMPENSATE", "r", "rock")).statusCode());

        HttpResponse<String> reused = post(repairBody("H-7"));
        assertEquals(409, reused.statusCode(), reused.body());
        assertEquals(30, getFlow().getIntValue("balance"));
    }

    @Test
    @DisplayName("count 为 0 返回 400，响应体仍是 Result")
    void rejectsZeroCount() throws Exception {
        HttpResponse<String> response = post(body("H-3", 0, "COMPENSATE", "r", "rock"));

        assertEquals(400, response.statusCode());
        assertEquals("400", JSON.parseObject(response.body()).getString("code"));
    }

    @Test
    @DisplayName("扣成负数返回 409，且不改数据")
    void rejectsOverdraft() throws Exception {
        HttpResponse<String> response = post(body("H-4", -1, "COMPENSATE", "r", "rock"));

        assertEquals(409, response.statusCode());
        assertEquals("409", JSON.parseObject(response.body()).getString("code"));
        assertEquals(0, getFlow().getIntValue("balance"));
    }

    @Test
    @DisplayName("REPAIR 修掉手改余额造成的差额，接口返回实际差额")
    void repairSettlesMismatch() throws Exception {
        jdbcTemplate.update("""
                INSERT INTO point_flow(message_id, point_code, count, order_id, created_at)
                VALUES ('order-created:9', ?, 100, NULL, NOW(3))""", ACCOUNT);
        jdbcTemplate.update("INSERT INTO point_tbl(point_code, count) VALUES (?, 107)", ACCOUNT);

        HttpResponse<String> response = post(repairBody("H-5"));
        assertEquals(200, response.statusCode(), response.body());

        JSONObject data = JSON.parseObject(response.body()).getJSONObject("data");
        assertTrue(data.getBooleanValue("applied"));
        assertEquals(-7, data.getIntValue("count"));
        assertEquals(100, data.getIntValue("balanceAfter"));
        assertEquals(100, getFlow().getIntValue("balance"));
    }

    private String body(String adjustNo, int count, String mode, String reason, String operator) {
        return JSON.toJSONString(Map.of("adjustNo", adjustNo, "pointCode", ACCOUNT, "count", count,
                "mode", mode, "reason", reason, "operator", operator));
    }

    private String repairBody(String adjustNo) {
        return JSON.toJSONString(Map.of("adjustNo", adjustNo, "pointCode", ACCOUNT,
                "mode", "REPAIR", "reason", "对账差异修复", "operator", "rock"));
    }

    private JSONObject getFlow() throws Exception {
        HttpResponse<String> response = CLIENT.send(HttpRequest.newBuilder(
                        URI.create(base() + "/point/flow?pointCode=" + ACCOUNT)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, response.statusCode(), response.body());
        return JSON.parseObject(response.body()).getJSONObject("data");
    }

    private HttpResponse<String> post(String json) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base() + "/point/adjust"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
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
                    String sql = Arrays.stream(rawSql.split("\n"))
                            .filter(line -> !line.trim().startsWith("--"))
                            .collect(Collectors.joining("\n"))
                            .trim();
                    if (!sql.isEmpty()) {
                        statement.execute(sql);
                    }
                }
            } catch (SQLException e) {
                throw new IllegalStateException("初始化积分/去重表失败", e);
            }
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
        throw new IllegalStateException("未找到 " + relativePath + "，集成测试无法初始化表结构");
    }
}
