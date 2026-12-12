package com.spring.cloud.common.message.admin;

import com.spring.cloud.common.message.MySqlOutboxSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 端点真的挂到 actuator 上之后的 HTTP 验收：路径、JSON 结构、重投调用都对。
 * <p>
 * 组件的单元测试不碰 web 层，但「有没有真的暴露出来」只能起一个容器来验，这里用随机端口的真实 Tomcat。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = OutboxAdminHttpTest.TestApp.class,
        properties = {
                "athena.reliable-message.admin.enabled=true",
                "management.endpoints.web.exposure.include=health,outbox",
                "athena.reliable-message.dispatch-interval=1h"
        })
class OutboxAdminHttpTest {

    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MySqlOutboxSupport.MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MySqlOutboxSupport.MYSQL::getUsername);
        registry.add("spring.datasource.password", MySqlOutboxSupport.MYSQL::getPassword);
    }

    @BeforeEach
    void setUp() {
        MySqlOutboxSupport.clean(jdbcTemplate);
        jdbcTemplate.update("INSERT INTO athena_outbox_message (message_id, topic, payload, status, owner, "
                        + "retry_count, next_retry_at, last_error, created_at, updated_at) "
                        + "VALUES ('http-dead', 'point.increase', 'SECRET', 'FAILED', NULL, 5, NOW(3), 'boom', NOW(3), NOW(3))");
    }

    @Test
    @DisplayName("GET /actuator/outbox 返回状态计数与死信摘要，不带 payload")
    void readOperationExposed() throws Exception {
        HttpResponse<String> response = CLIENT.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/outbox")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("\"supported\":true"), response.body());
        assertTrue(response.body().contains("\"failed\":1"), response.body());
        assertTrue(response.body().contains("http-dead"), response.body());
        assertTrue(response.body().contains("\"patrol\":{\"stalePending\":"),
                "巡检默认开着，概览里应带巡检读数：" + response.body());
        assertTrue(response.body().contains("\"nextRunAt\":"),
                "巡检启动后就该有下一轮时间，运维据此判断读数是新鲜的：" + response.body());
        assertTrue(response.body().contains("\"archive\":null"),
                "归档默认关，读数是 null 而不是 0：" + response.body());
        assertFalse(response.body().contains("SECRET"), "响应里不能出现 payload：" + response.body());
    }

    @Test
    @DisplayName("POST /actuator/outbox 重投后记录回到 PENDING")
    void writeOperationExposed() throws Exception {
        HttpResponse<String> response = CLIENT.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/actuator/outbox"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"messageIds\":\"http-dead\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.body().contains("\"requested\":1"), response.body());
        assertTrue(response.body().contains("\"replayed\":1"), response.body());
        assertEquals("PENDING", jdbcTemplate.queryForObject(
                "SELECT status FROM athena_outbox_message WHERE message_id = 'http-dead'", String.class));
    }

    /**
     * 测试用的最小应用：只为把自动装配与 actuator 一起拉起来。
     */
    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class TestApp {
    }
}
