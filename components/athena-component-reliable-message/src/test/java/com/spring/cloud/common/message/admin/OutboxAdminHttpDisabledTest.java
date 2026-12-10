package com.spring.cloud.common.message.admin;

import com.spring.cloud.common.message.MySqlOutboxSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 默认配置下的 404：即使把 outbox 写进 exposure.include，没打开 admin.enabled 也不该有端点。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = OutboxAdminHttpDisabledTest.TestApp.class,
        properties = {
                "management.endpoints.web.exposure.include=health,outbox",
                "athena.reliable-message.dispatch-interval=1h"
        })
class OutboxAdminHttpDisabledTest {

    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MySqlOutboxSupport.MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MySqlOutboxSupport.MYSQL::getUsername);
        registry.add("spring.datasource.password", MySqlOutboxSupport.MYSQL::getPassword);
    }

    @Test
    @DisplayName("admin.enabled 默认 false 时 /actuator/outbox 不可访问")
    void notExposedByDefault() throws Exception {
        HttpResponse<String> response = CLIENT.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/outbox")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(404, response.statusCode(), response.body());
    }

    /**
     * 测试用的最小应用。
     */
    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class TestApp {
    }
}
