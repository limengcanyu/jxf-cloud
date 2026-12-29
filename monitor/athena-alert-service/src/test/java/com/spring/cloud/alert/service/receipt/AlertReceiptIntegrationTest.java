package com.spring.cloud.alert.service.receipt;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 回执链路端到端：真实 MySQL + 真实 HTTP，POST 的是 Alertmanager 原样报文，
 * 覆盖「重复投递收敛 / 确认后清零 / 新一轮重新待确认 / 恢复复用同一行 / 404 / limit」。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.kafka.listener.auto-startup=false")
class AlertReceiptIntegrationTest {

    private static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withDatabaseName("alert")
            .withUsername("test")
            .withPassword("test")
            .withUrlParam("connectTimeout", "5000")
            .withUrlParam("socketTimeout", "60000");

    static {
        MYSQL.start();
        initSchema();
    }

    @Value("${local.server.port}")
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
        jdbcTemplate.update("DELETE FROM alert_event");
        jdbcTemplate.update("DELETE FROM alert_ack");
    }

    @Test
    @DisplayName("firing 落一行，重复投递仍是一行，pending=1")
    void recordsFiringOnce() {
        assertEquals("alert ok", post("/alertByAlertmanager", webhook("firing", "fp-1", "AthenaX",
                "2026-12-13T08:00:00Z", null)));
        post("/alertByAlertmanager", webhook("firing", "fp-1", "AthenaX", "2026-12-13T08:00:00Z", null));

        assertEquals(1, count("SELECT COUNT(*) FROM alert_event"));
        assertEquals("FIRING", jdbcTemplate.queryForObject("SELECT status FROM alert_event", String.class));
        assertEquals("order-service", jdbcTemplate.queryForObject("SELECT application FROM alert_event", String.class));
        assertEquals("https://example.com/runbook.md#alert-athenax",
                jdbcTemplate.queryForObject("SELECT runbook_url FROM alert_event", String.class));

        String pending = get("/alert/pending");
        assertTrue(pending.contains("\"code\":\"0\""), pending);
        assertTrue(pending.contains("fp-1"), pending);
        assertTrue(pending.contains("AthenaX"), pending);
    }

    @Test
    @DisplayName("确认后 pending 清零，重复确认只留一条且不报错")
    void ackClearsPending() {
        post("/alertByAlertmanager", webhook("firing", "fp-2", "AthenaX", "2026-12-13T08:00:00Z", null));

        String body = post("/alert/ack", "{\"fingerprint\":\"fp-2\",\"by\":\"rock\",\"note\":\"在看\"}");
        assertTrue(body.contains("\"code\":\"0\""), body);
        assertTrue(get("/alert/pending").contains("\"data\":[]"), "确认后不应再有待确认");
        assertEquals(0, count("SELECT COUNT(*) FROM (SELECT 1 FROM alert_event e WHERE e.status = 'FIRING' "
                + "AND NOT EXISTS (SELECT 1 FROM alert_ack a WHERE a.fingerprint = e.fingerprint "
                + "AND a.starts_at >= e.starts_at)) t"));

        post("/alert/ack", "{\"fingerprint\":\"fp-2\",\"by\":\"rock\",\"note\":\"再看一遍\"}");
        assertEquals(1, count("SELECT COUNT(*) FROM alert_ack"));
        assertEquals("再看一遍", jdbcTemplate.queryForObject("SELECT note FROM alert_ack", String.class));
    }

    @Test
    @DisplayName("确认后同一告警又起新一轮，重新变成待确认")
    void newRoundIsPendingAgain() {
        post("/alertByAlertmanager", webhook("firing", "fp-3", "AthenaX", "2026-12-13T08:00:00Z", null));
        post("/alert/ack", "{\"fingerprint\":\"fp-3\",\"by\":\"rock\"}");
        assertTrue(get("/alert/pending").contains("\"data\":[]"));

        post("/alertByAlertmanager", webhook("firing", "fp-3", "AthenaX", "2026-12-13T09:00:00Z", null));

        assertEquals(2, count("SELECT COUNT(*) FROM alert_event"));
        String pending = get("/alert/pending");
        assertTrue(pending.contains("fp-3"), pending);
        assertTrue(pending.contains("2026-12-13T09:00:00Z"), "待确认的应是新一轮：" + pending);
    }

    @Test
    @DisplayName("resolved 复用同一行，状态变 RESOLVED，pending 归零")
    void resolvedReusesRow() {
        // startsAt 带毫秒：Alertmanager 真发的就是这种精度，别只测整秒
        post("/alertByAlertmanager", webhook("firing", "fp-4", "AthenaX", "2026-12-13T08:00:00.123Z", null));
        post("/alertByAlertmanager", webhook("resolved", "fp-4", "AthenaX", "2026-12-13T08:00:00.123Z",
                "2026-12-13T08:06:00.456Z"));

        assertEquals(1, count("SELECT COUNT(*) FROM alert_event"));
        assertEquals("RESOLVED", jdbcTemplate.queryForObject("SELECT status FROM alert_event", String.class));
        assertTrue(jdbcTemplate.queryForObject("SELECT ends_at FROM alert_event", Object.class) != null);
        assertTrue(get("/alert/pending").contains("\"data\":[]"));
    }

    @Test
    @DisplayName("确认不存在的 fingerprint 返回 404")
    void ackUnknownFingerprint() {
        String body = post("/alert/ack", "{\"fingerprint\":\"nope\",\"by\":\"rock\"}");

        assertTrue(body.contains("\"code\":\"404\""), body);
    }

    @Test
    @DisplayName("确认缺 by 返回 400")
    void ackWithoutBy() {
        post("/alertByAlertmanager", webhook("firing", "fp-6", "AthenaX", "2026-12-13T08:00:00Z", null));

        assertTrue(post("/alert/ack", "{\"fingerprint\":\"fp-6\"}").contains("\"code\":\"400\""));
        assertEquals(0, count("SELECT COUNT(*) FROM alert_ack"));
    }

    @Test
    @DisplayName("events 按接收时间倒序，limit 生效，since 可以过滤")
    void eventsOrderedAndLimited() {
        post("/alertByAlertmanager", webhook("firing", "fp-a", "AthenaA", "2026-12-13T08:00:00Z", null));
        post("/alertByAlertmanager", webhook("firing", "fp-b", "AthenaB", "2026-12-13T08:01:00Z", null));
        post("/alertByAlertmanager", webhook("firing", "fp-c", "AthenaC", "2026-12-13T08:02:00Z", null));

        String limited = get("/alert/events?limit=2");
        assertTrue(limited.contains("AthenaC") && limited.contains("AthenaB"), limited);
        assertTrue(!limited.contains("AthenaA"), "limit=2 不该带出第三条：" + limited);

        assertTrue(get("/alert/events?since=2099-01-01T00:00:00Z").contains("\"data\":[]"));
        assertTrue(get("/alert/events?since=2026-12-13").contains("\"code\":\"400\""), "非法 since 应 400");
    }

    @Test
    @DisplayName("缺 fingerprint 的脏告警跳过，不写库但接口仍返回 ok")
    void skipsDirtyAlert() {
        String dirty = """
                {"version":"4","status":"firing","groupKey":"g","alerts":[
                  {"status":"firing","labels":{"alertname":"NoFingerprint"},"annotations":{},
                   "startsAt":"2026-12-13T08:00:00Z"}]}""";

        assertEquals("alert ok", post("/alertByAlertmanager", dirty));
        assertEquals(0, count("SELECT COUNT(*) FROM alert_event"));

        // 空 body 也不能 400：Alertmanager 探活/手敲时常有，接口要容错（required=false）
        assertEquals("alert ok", post("/alertByAlertmanager", ""));
    }

    private String post(String path, String json) {
        return RestClient.create()
                .post().uri("http://127.0.0.1:" + port + path)
                .contentType(MediaType.APPLICATION_JSON)
                .body(json)
                .retrieve()
                .body(String.class);
    }

    private String get(String path) {
        return RestClient.create()
                .get().uri("http://127.0.0.1:" + port + path)
                .retrieve()
                .body(String.class);
    }

    private int count(String sql) {
        Integer value = jdbcTemplate.queryForObject(sql, Integer.class);
        return value == null ? 0 : value;
    }

    private static String webhook(String status, String fingerprint, String alertName, String startsAt,
                                  String endsAt) {
        return """
                {"version":"4","status":"%s","groupKey":"{}:{alertname=\\"%s\\"}","alerts":[
                  {"status":"%s","labels":{"alertname":"%s","severity":"warning","application":"order-service"},
                   "annotations":{"summary":"测试告警","runbook_url":"https://example.com/runbook.md#alert-athenax"},
                   "startsAt":"%s","endsAt":%s,"fingerprint":"%s"}]}"""
                .formatted(status, alertName, status, alertName, startsAt,
                        endsAt == null ? "null" : "\"" + endsAt + "\"", fingerprint);
    }

    // ---- schema ----

    private static void initSchema() {
        StringBuilder script = new StringBuilder(readSchemaScript("reliable-message.sql"))
                .append(";\n").append(readSchemaScript("alert.sql"));
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(),
                MYSQL.getPassword());
             Statement statement = connection.createStatement()) {
            for (String rawSql : script.toString().split(";")) {
                String sql = stripComments(rawSql);
                if (!sql.isEmpty()) {
                    statement.execute(sql);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("初始化告警回执表失败", e);
        }
    }

    private static String stripComments(String sql) {
        return Arrays.stream(sql.split("\n"))
                .filter(line -> !line.trim().startsWith("--"))
                .collect(Collectors.joining("\n"))
                .trim();
    }

    private static String readSchemaScript(String fileName) {
        Path[] candidates = {Path.of("docs/sql/" + fileName),
                Path.of("../../docs/sql/" + fileName),
                Path.of("../../../docs/sql/" + fileName)};
        for (Path candidate : candidates) {
            if (Files.exists(candidate)) {
                try {
                    return Files.readString(candidate);
                } catch (IOException e) {
                    throw new IllegalStateException("读取 " + candidate + " 失败", e);
                }
            }
        }
        throw new IllegalStateException("未找到 docs/sql/" + fileName + "，集成测试无法初始化表结构");
    }
}
