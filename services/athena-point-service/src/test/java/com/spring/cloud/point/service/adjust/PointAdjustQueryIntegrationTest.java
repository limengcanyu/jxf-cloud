package com.spring.cloud.point.service.adjust;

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
import java.util.ArrayList;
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
 * 调账记录查询端到端：真实 MySQL + 真实 Tomcat，重点验键集翻页不重不漏。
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
        "logging.file.name=target/logs/point-adjust-query-test.log"
})
class PointAdjustQueryIntegrationTest {

    private static final String ACCOUNT = "U-adjust-query";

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
    }

    @Test
    @DisplayName("三笔调账按 id 倒序返回，字段与审计表一致")
    void returnsAdjustsNewestFirst() throws Exception {
        seedThree();

        JSONObject data = get("/point/adjust?pointCode=" + ACCOUNT).getJSONObject("data");
        assertEquals(ACCOUNT, data.getString("pointCode"));
        assertFalse(data.getBooleanValue("hasMore"));

        JSONArray adjusts = data.getJSONArray("adjusts");
        assertEquals(3, adjusts.size());
        assertEquals(List.of("Q-3", "Q-2", "Q-1"), adjustNos(adjusts));
        JSONObject latest = adjusts.getJSONObject(0);
        assertEquals(30, latest.getIntValue("count"));
        assertEquals(30, latest.getIntValue("balanceBefore"));
        assertEquals(60, latest.getIntValue("balanceAfter"));
        assertEquals("对账差异调整", latest.getString("reason"));
        assertEquals("rock", latest.getString("operator"));
        assertTrue(latest.getString("createdAt").matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3}"));
        assertTrue(latest.getLongValue("id") > 0);
    }

    @Test
    @DisplayName("limit 生效并给出 hasMore")
    void honoursLimitAndHasMore() throws Exception {
        seedThree();

        JSONObject data = get("/point/adjust?pointCode=" + ACCOUNT + "&limit=2").getJSONObject("data");

        assertEquals(List.of("Q-3", "Q-2"), adjustNos(data.getJSONArray("adjusts")));
        assertTrue(data.getBooleanValue("hasMore"));
    }

    @Test
    @DisplayName("beforeId 翻页不重不漏")
    void pagesWithoutOverlap() throws Exception {
        seedThree();

        JSONObject firstPage = get("/point/adjust?pointCode=" + ACCOUNT + "&limit=2").getJSONObject("data");
        JSONArray firstRows = firstPage.getJSONArray("adjusts");
        long cursor = firstRows.getJSONObject(firstRows.size() - 1).getLongValue("id");

        JSONObject secondPage = get("/point/adjust?pointCode=" + ACCOUNT + "&limit=2&beforeId=" + cursor)
                .getJSONObject("data");

        assertEquals(List.of("Q-3", "Q-2"), adjustNos(firstRows));
        assertEquals(List.of("Q-1"), adjustNos(secondPage.getJSONArray("adjusts")));
        assertFalse(secondPage.getBooleanValue("hasMore"));
    }

    @Test
    @DisplayName("未知账户返回空列表而不是 404")
    void returnsEmptyForUnknownAccount() throws Exception {
        JSONObject data = get("/point/adjust?pointCode=U-nobody").getJSONObject("data");

        assertEquals(0, data.getJSONArray("adjusts").size());
        assertFalse(data.getBooleanValue("hasMore"));
    }

    @Test
    @DisplayName("缺参或参数越界返回 400，响应体仍是 Result")
    void rejectsInvalidParameters() throws Exception {
        HttpResponse<String> missing = send("/point/adjust");
        assertEquals(400, missing.statusCode());
        assertEquals("400", JSON.parseObject(missing.body()).getString("code"));

        assertEquals(400, send("/point/adjust?pointCode=" + ACCOUNT + "&limit=0").statusCode());
        assertEquals(400, send("/point/adjust?pointCode=" + ACCOUNT + "&beforeId=0").statusCode());
    }

    private void seedThree() throws Exception {
        post("Q-1", 10);
        post("Q-2", 20);
        post("Q-3", 30);
    }

    private void post(String adjustNo, int count) throws Exception {
        String json = JSON.toJSONString(Map.of("adjustNo", adjustNo, "pointCode", ACCOUNT, "count", count,
                "mode", "COMPENSATE", "reason", "对账差异调整", "operator", "rock"));
        HttpResponse<String> response = CLIENT.send(HttpRequest.newBuilder(URI.create(base() + "/point/adjust"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, response.statusCode(), response.body());
    }

    private static List<String> adjustNos(JSONArray adjusts) {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < adjusts.size(); i++) {
            ids.add(adjusts.getJSONObject(i).getString("adjustNo"));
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
