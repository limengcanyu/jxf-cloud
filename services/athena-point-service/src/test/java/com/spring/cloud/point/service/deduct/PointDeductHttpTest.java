package com.spring.cloud.point.service.deduct;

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
 * 扣减接口端到端：真实 MySQL + 真实 Tomcat。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.profiles.active=dev",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "seata.enabled=false",
        "athena.point.deduct.enabled=true",
        "logging.file.name=target/logs/point-deduct-http-test.log"
})
class PointDeductHttpTest {

    private static final String ACCOUNT = "U-deduct-http";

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
        jdbcTemplate.update("DELETE FROM point_adjust");
        jdbcTemplate.update("DELETE FROM point_flow");
        jdbcTemplate.update("DELETE FROM point_tbl");
        jdbcTemplate.update("DELETE FROM point_lot");
        jdbcTemplate.update("""
                INSERT INTO point_flow(message_id, point_code, count, order_id, created_at)
                VALUES ('order-created:seed', ?, 100, NULL, NOW(3))""", ACCOUNT);
        jdbcTemplate.update("INSERT INTO point_tbl(point_code, count) VALUES (?, 100)", ACCOUNT);
    }

    @Test
    @DisplayName("扣减成功返回 200，流水里是负数")
    void deductsAndFlowIsNegative() throws Exception {
        HttpResponse<String> response = post(body("H-1", 30));
        assertEquals(200, response.statusCode(), response.body());

        JSONObject data = JSON.parseObject(response.body()).getJSONObject("data");
        assertTrue(data.getBooleanValue("applied"));
        assertEquals(70, data.getIntValue("balanceAfter"));

        JSONObject flow = getFlow();
        assertEquals(70, flow.getIntValue("balance"));
        JSONObject latest = flow.getJSONArray("flows").getJSONObject(0);
        assertEquals("point-deduct:H-1", latest.getString("messageId"));
        assertEquals(-30, latest.getIntValue("count"));
    }

    @Test
    @DisplayName("同号重试返回 applied=false，余额只扣一次")
    void duplicateReturnsSameResult() throws Exception {
        assertEquals(200, post(body("H-2", 20)).statusCode());
        HttpResponse<String> retry = post(body("H-2", 20));
        assertEquals(200, retry.statusCode());

        assertFalse(JSON.parseObject(retry.body()).getJSONObject("data").getBooleanValue("applied"));
        assertEquals(80, getFlow().getIntValue("balance"));
    }

    @Test
    @DisplayName("同一个 deductNo 换了账户或数量：HTTP 409，余额与流水都不动")
    void rejectsReusedDeductNo() throws Exception {
        assertEquals(200, post(body("H-5", 20)).statusCode());

        // 换账户
        HttpResponse<String> otherAccount = post(JSON.toJSONString(
                Map.of("deductNo", "H-5", "pointCode", "U-other-http", "count", 20)));
        assertEquals(409, otherAccount.statusCode(), otherAccount.body());
        assertTrue(JSON.parseObject(otherAccount.body()).getString("message").contains("同一个 deductNo"),
                otherAccount.body());
        // 改数量
        assertEquals(409, post(body("H-5", 21)).statusCode());

        assertEquals(80, getFlow().getIntValue("balance"));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM point_flow WHERE message_id = 'point-deduct:H-5'", Integer.class));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM point_tbl WHERE point_code = 'U-other-http'", Integer.class));

        // 换回原参数：还是重放，凭证没被这次冲突污染
        HttpResponse<String> again = post(body("H-5", 20));
        assertEquals(200, again.statusCode(), again.body());
        assertFalse(JSON.parseObject(again.body()).getJSONObject("data").getBooleanValue("applied"));
        assertEquals(80, getFlow().getIntValue("balance"));
    }

    @Test
    @DisplayName("余额不足返回 409，余额不变")
    void rejectsInsufficient() throws Exception {
        HttpResponse<String> response = post(body("H-3", 101));

        assertEquals(409, response.statusCode());
        assertEquals("409", JSON.parseObject(response.body()).getString("code"));
        assertEquals(100, getFlow().getIntValue("balance"));
    }

    @Test
    @DisplayName("count 非正数返回 400")
    void rejectsInvalidCount() throws Exception {
        HttpResponse<String> response = post(body("H-4", 0));

        assertEquals(400, response.statusCode());
        assertEquals("400", JSON.parseObject(response.body()).getString("code"));
    }

    private String body(String deductNo, int count) {
        return JSON.toJSONString(Map.of("deductNo", deductNo, "pointCode", ACCOUNT, "count", count));
    }

    private JSONObject getFlow() throws Exception {
        HttpResponse<String> response = CLIENT.send(HttpRequest.newBuilder(
                        URI.create(base() + "/point/flow?pointCode=" + ACCOUNT)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, response.statusCode(), response.body());
        return JSON.parseObject(response.body()).getJSONObject("data");
    }

    private HttpResponse<String> post(String json) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base() + "/point/deduct"))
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
