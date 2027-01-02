package com.spring.cloud.gateway;

import com.alibaba.fastjson2.JSONObject;
import com.spring.cloud.common.constant.TokenConst;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 网关限流集成测试：真实 Redis 容器 + 真实 Netty，验证「突发额度用完后 429、按用户维度互相独立」。
 * <p>
 * replenishRate=1、burstCapacity=2，桶容量小，断言不依赖精确计时。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.application.name=athena-gateway-ratelimit-it",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false",
        "spring.cloud.sentinel.enabled=false",
        "spring.cloud.sentinel.filter.enabled=false",
        "spring.main.allow-bean-definition-overriding=true",
        "athena.gateway.auth.whitelist[0]=/**",
        "athena.gateway.ratelimit.enabled=true",
        "athena.gateway.ratelimit.replenish-rate=1",
        "athena.gateway.ratelimit.burst-capacity=2"
})
class GatewayRateLimitIntegrationTest {

    private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();

    private static final HttpServer DOWNSTREAM = startDownstream();

    private static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withExposedPorts(6379);

    static {
        REDIS.start();
    }

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        String uri = "http://localhost:" + DOWNSTREAM.getAddress().getPort();
        registry.add("spring.cloud.gateway.server.webflux.routes[0].id", () -> "stub-api");
        registry.add("spring.cloud.gateway.server.webflux.routes[0].uri", () -> uri);
        registry.add("spring.cloud.gateway.server.webflux.routes[0].predicates[0]", () -> "Path=/stub/**");
        registry.add("spring.cloud.gateway.server.webflux.routes[0].filters[0]", () -> "StripPrefix=1");
    }

    @AfterAll
    static void tearDown() {
        DOWNSTREAM.stop(0);
        REDIS.stop();
    }

    @Test
    @DisplayName("同一维度突发 2 次通过，第 3 次返回 429 且响应体是统一 Result")
    void burstThenRejected() throws Exception {
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            statuses.add(send(HttpRequest.newBuilder(gatewayUrl("/stub/hello")).GET()).statusCode());
        }

        assertEquals(200, statuses.get(0));
        assertEquals(200, statuses.get(1));
        assertEquals(429, statuses.get(2));

        HttpResponse<String> rejected = send(HttpRequest.newBuilder(gatewayUrl("/stub/hello")).GET());
        assertEquals(429, rejected.statusCode());
        JSONObject body = JSONObject.parseObject(rejected.body());
        assertEquals("429", body.getString("code"));
        assertEquals("请求过于频繁，请稍后重试", body.getString("message"));
        assertEquals("1", rejected.headers().firstValue("Retry-After").orElse(""));
    }

    @Test
    @DisplayName("不同用户维度互不影响，各自有独立额度")
    void differentUsersHaveSeparateBuckets() throws Exception {
        int firstUserHit = send(HttpRequest.newBuilder(gatewayUrl("/stub/hello"))
                .header(TokenConst.USER_ID, "U-RATE-1").GET()).statusCode();
        int secondUserHit = send(HttpRequest.newBuilder(gatewayUrl("/stub/hello"))
                .header(TokenConst.USER_ID, "U-RATE-2").GET()).statusCode();

        assertEquals(200, firstUserHit);
        assertEquals(200, secondUserHit);
        assertTrue(REDIS.isRunning());
    }

    private URI gatewayUrl(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private static HttpResponse<String> send(HttpRequest.Builder builder) throws IOException, InterruptedException {
        return HTTP_CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpServer startDownstream() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
            server.createContext("/", exchange -> {
                byte[] bytes = "{\"code\":\"0\",\"message\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException("启动下游桩服务失败", e);
        }
    }
}
