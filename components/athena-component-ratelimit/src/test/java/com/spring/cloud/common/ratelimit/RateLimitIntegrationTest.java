package com.spring.cloud.common.ratelimit;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.spring.cloud.common.dto.Result;
import com.spring.cloud.common.ratelimit.annotation.RateLimit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 端到端集成测试：真实 Spring 上下文 + 真实 Redis + 真实 HTTP，验证 429 与令牌补充。
 */
@Testcontainers
@SpringBootTest(classes = RateLimitIntegrationTest.TestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "logging.file.name=target/logs/ratelimit-integration.log",
                "athena.ratelimit.key-prefix=athena:rate:it"
        })
class RateLimitIntegrationTest {

    @Container
    private static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withExposedPorts(6379);

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @Test
    @DisplayName("同一维度三次放行，第四次 429")
    void fourthRequestRejected() throws IOException, InterruptedException {
        assertThat(get("/sms?phone=13800000001").statusCode()).isEqualTo(200);
        assertThat(get("/sms?phone=13800000001").statusCode()).isEqualTo(200);
        assertThat(get("/sms?phone=13800000001").statusCode()).isEqualTo(200);

        HttpResponse<String> rejected = get("/sms?phone=13800000001");

        assertThat(rejected.statusCode()).isEqualTo(429);
        assertThat(code(rejected)).isEqualTo("429");
        assertThat(message(rejected)).isEqualTo("请求过于频繁，请稍后再试");
    }

    @Test
    @DisplayName("不同手机号各自独立计数")
    void differentKeyIndependent() throws IOException, InterruptedException {
        assertThat(get("/sms?phone=13900000001").statusCode()).isEqualTo(200);
        assertThat(get("/sms?phone=13900000001").statusCode()).isEqualTo(200);
        assertThat(get("/sms?phone=13900000001").statusCode()).isEqualTo(200);

        assertThat(get("/sms?phone=13900000002").statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("等待一秒后令牌补充，请求重新放行")
    void tokenRefilledAfterWait() throws IOException, InterruptedException {
        assertThat(get("/sms?phone=13700000001").statusCode()).isEqualTo(200);
        assertThat(get("/sms?phone=13700000001").statusCode()).isEqualTo(200);
        assertThat(get("/sms?phone=13700000001").statusCode()).isEqualTo(200);
        assertThat(get("/sms?phone=13700000001").statusCode()).isEqualTo(429);

        Thread.sleep(1100);

        assertThat(get("/sms?phone=13700000001").statusCode()).isEqualTo(200);
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private String code(HttpResponse<String> response) {
        return body(response).getString("code");
    }

    private String message(HttpResponse<String> response) {
        return body(response).getString("message");
    }

    private JSONObject body(HttpResponse<String> response) {
        return JSON.parseObject(response.body());
    }

    /**
     * 最小测试应用：只要 Web + 限流自动装配。
     */
    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import(DemoController.class)
    static class TestApplication {
    }

    /**
     * 演示控制器：每秒 1 个令牌、桶容量 3。
     */
    @RestController
    static class DemoController {

        @GetMapping("/sms")
        @RateLimit(permits = 1, burst = 3, key = "#phone")
        public Result send(@RequestParam("phone") String phone) {
            return Result.builder().code(Result.SUCCESS_CODE).data(phone).build();
        }
    }
}
