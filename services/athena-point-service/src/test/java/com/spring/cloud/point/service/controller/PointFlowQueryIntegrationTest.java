package com.spring.cloud.point.service.controller;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.spring.cloud.point.service.service.PointService;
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
import java.util.concurrent.TimeUnit;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 查询接口端到端：真实 MySQL + 真实 Tomcat。
 *
 * <p>断言的是 HTTP 响应本身：顺序、条数、错误码与响应体形状。校验只在 service 层做，
 * 所以这里也要确认 controller 没有把 400 变成 500 或空列表。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.profiles.active=dev",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "seata.enabled=false",
        "logging.file.name=target/logs/point-flow-query-test.log"
})
class PointFlowQueryIntegrationTest {

    private static final String ACCOUNT = "U-flow-query";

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
    private PointService pointService;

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
    @DisplayName("按时间倒序返回流水并带上余额")
    void returnsFlowsNewestFirst() throws Exception {
        seedThreeFlows();

        JSONObject body = get("/point/flow?pointCode=" + ACCOUNT);
        assertEquals("0", body.getString("code"));

        JSONObject data = body.getJSONObject("data");
        assertEquals(ACCOUNT, data.getString("pointCode"));
        assertEquals(30, data.getIntValue("balance"));

        JSONArray flows = data.getJSONArray("flows");
        assertEquals(3, flows.size());
        assertEquals(List.of("order-created:3", "order-created:2", "order-created:1"), messageIds(flows));
        assertEquals(15, flows.getJSONObject(0).getIntValue("count"));
        assertEquals(3, flows.getJSONObject(0).getIntValue("orderId"));
        assertTrue(flows.getJSONObject(0).getString("createdAt")
                .matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3}"));
    }

    @Test
    @DisplayName("limit 生效且拿的是最新的几条")
    void honoursLimit() throws Exception {
        seedThreeFlows();

        JSONObject data = get("/point/flow?pointCode=" + ACCOUNT + "&limit=2").getJSONObject("data");

        assertEquals(2, data.getJSONArray("flows").size());
        assertEquals(List.of("order-created:3", "order-created:2"), messageIds(data.getJSONArray("flows")));
    }

    @Test
    @DisplayName("非法参数返回 400，且响应体仍是 Result")
    void rejectsInvalidParameters() throws Exception {
        HttpResponse<String> missing = send("/point/flow");
        assertEquals(400, missing.statusCode());
        assertEquals("400", JSON.parseObject(missing.body()).getString("code"));

        HttpResponse<String> badLimit = send("/point/flow?pointCode=" + ACCOUNT + "&limit=0");
        assertEquals(400, badLimit.statusCode());
        assertEquals("400", JSON.parseObject(badLimit.body()).getString("code"));

        HttpResponse<String> tooLong = send("/point/flow?pointCode=" + "x".repeat(65));
        assertEquals(400, tooLong.statusCode());
    }

    @Test
    @DisplayName("账户没有流水时返回空列表而不是 404")
    void returnsEmptyForUnknownAccount() throws Exception {
        JSONObject data = get("/point/flow?pointCode=U-nobody").getJSONObject("data");

        assertEquals(0, data.getIntValue("balance"));
        assertEquals(0, data.getJSONArray("flows").size());
    }

    private void seedThreeFlows() throws InterruptedException {
        pointService.creditOnce("order-created:1", ACCOUNT, 5, 1);
        TimeUnit.MILLISECONDS.sleep(5);
        pointService.creditOnce("order-created:2", ACCOUNT, 10, 2);
        TimeUnit.MILLISECONDS.sleep(5);
        pointService.creditOnce("order-created:3", ACCOUNT, 15, 3);
    }

    private static List<String> messageIds(JSONArray flows) {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < flows.size(); i++) {
            ids.add(flows.getJSONObject(i).getString("messageId"));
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
