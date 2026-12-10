package com.spring.cloud.gateway;

import com.alibaba.fastjson2.JSONObject;
import com.spring.cloud.common.constant.RequestConst;
import com.spring.cloud.common.constant.TokenConst;
import com.spring.cloud.common.entity.TokenEntity;
import com.spring.cloud.common.util.JwtRsaUtil;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 网关联调测试：真实启动网关（Netty），下游用 JDK 内置 HttpServer 充当服务，验证
 * 「白名单直通 → token 校验 → 覆盖身份头 → 转发」的完整链路。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.application.name=athena-gateway-it",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false",
        "spring.cloud.sentinel.enabled=false",
        "spring.cloud.sentinel.filter.enabled=false",
        "spring.main.allow-bean-definition-overriding=true",
        "athena.gateway.ratelimit.enabled=false"
})
class GatewayRoutingIntegrationTest {

    private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();

    private static final AtomicInteger DOWNSTREAM_HITS = new AtomicInteger();

    private static final AtomicReference<Map<String, String>> LAST_HEADERS = new AtomicReference<>(Map.of());

    private static final HttpServer DOWNSTREAM = startDownstream();

    static {
        initJwtKeys();
    }

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void routeProperties(DynamicPropertyRegistry registry) {
        String uri = "http://localhost:" + DOWNSTREAM.getAddress().getPort();
        registry.add("spring.cloud.gateway.server.webflux.routes[0].id", () -> "stub-api");
        registry.add("spring.cloud.gateway.server.webflux.routes[0].uri", () -> uri);
        registry.add("spring.cloud.gateway.server.webflux.routes[0].predicates[0]", () -> "Path=/stub/**");
        registry.add("spring.cloud.gateway.server.webflux.routes[1].id", () -> "stub-user");
        registry.add("spring.cloud.gateway.server.webflux.routes[1].uri", () -> uri);
        registry.add("spring.cloud.gateway.server.webflux.routes[1].predicates[0]", () -> "Path=/user/**");
    }

    @AfterAll
    static void stopDownstream() {
        System.clearProperty("jwt.private-key");
        System.clearProperty("jwt.public-key");
        DOWNSTREAM.stop(0);
    }

    @Test
    @DisplayName("非白名单路径缺少 token 返回 401，且不转发到下游")
    void missingTokenIsRejectedBeforeRouting() {
        int hitsBefore = DOWNSTREAM_HITS.get();

        HttpResponse<String> response = send(HttpRequest.newBuilder(url("/stub/hello")).GET());

        assertEquals(401, response.statusCode());
        JSONObject body = JSONObject.parseObject(response.body());
        assertEquals("401", body.getString("code"));
        assertEquals(hitsBefore, DOWNSTREAM_HITS.get());
    }

    @Test
    @DisplayName("token 无效返回 401")
    void invalidTokenIsRejected() {
        HttpResponse<String> response = send(HttpRequest.newBuilder(url("/stub/hello"))
                .header(RequestConst.TOKEN, "not-a-jwt"));

        assertEquals(401, response.statusCode());
    }

    @Test
    @DisplayName("token 有效时用 claims 覆盖客户端伪造的身份头，下游读到网关写入的值")
    void validTokenRewritesIdentityHeaders() {
        String token = JwtRsaUtil.creatToken(TokenEntity.builder()
                .tenantId("T000001")
                .companyId("C000001")
                .userId("U000001")
                .loginUUID(UUID.randomUUID().toString().replace("-", ""))
                .build());

        HttpResponse<String> response = send(HttpRequest.newBuilder(url("/stub/hello"))
                .header(RequestConst.TOKEN, token)
                .header(TokenConst.TENANT_ID, "T-FORGED")
                .header(TokenConst.USER_ID, "U-FORGED")
                .GET());

        assertEquals(200, response.statusCode());
        Map<String, String> headers = LAST_HEADERS.get();
        assertEquals("T000001", headers.get(TokenConst.TENANT_ID));
        assertEquals("C000001", headers.get(TokenConst.COMPANY_ID));
        assertEquals("U000001", headers.get(TokenConst.USER_ID));
        assertEquals(TokenConst.VERIFY_SIGNATURE_SUCCESS, headers.get(TokenConst.VERIFY_SIGNATURE));
    }

    @Test
    @DisplayName("白名单路径不带 token 也能转发到下游")
    void whitelistedPathPassesThrough() {
        int hitsBefore = DOWNSTREAM_HITS.get();

        HttpResponse<String> response = send(HttpRequest.newBuilder(url("/user/login"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"username\":\"admin\",\"password\":\"123456\"}")));

        assertEquals(200, response.statusCode());
        assertEquals(hitsBefore + 1, DOWNSTREAM_HITS.get());
    }

    private URI url(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private static HttpResponse<String> send(HttpRequest.Builder builder) {
        HttpRequest request = builder.build();
        for (int attempt = 1; ; attempt++) {
            try {
                return HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            } catch (java.net.ConnectException e) {
                // 高负载机器上 Netty 端口可能尚未开始 accept，短暂重试避免误报
                if (attempt >= 30) {
                    throw new IllegalStateException("调用网关失败", e);
                }
                try {
                    Thread.sleep(200L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("调用网关被中断", interrupted);
                }
            } catch (IOException e) {
                throw new IllegalStateException("调用网关失败", e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("调用网关被中断", e);
            }
        }
    }

    /**
     * 下游桩服务：记录收到的身份头并返回 200，用于断言网关改写结果。
     */
    private static HttpServer startDownstream() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/", exchange -> {
                DOWNSTREAM_HITS.incrementAndGet();
                Map<String, String> headers = new LinkedHashMap<>();
                headers.put(TokenConst.TENANT_ID, exchange.getRequestHeaders().getFirst(TokenConst.TENANT_ID));
                headers.put(TokenConst.COMPANY_ID, exchange.getRequestHeaders().getFirst(TokenConst.COMPANY_ID));
                headers.put(TokenConst.USER_ID, exchange.getRequestHeaders().getFirst(TokenConst.USER_ID));
                headers.put(TokenConst.VERIFY_SIGNATURE,
                        exchange.getRequestHeaders().getFirst(TokenConst.VERIFY_SIGNATURE));
                LAST_HEADERS.set(headers);

                byte[] body = new JSONObject()
                        .fluentPut("path", exchange.getRequestURI().getPath())
                        .fluentPut("status", "ok")
                        .toJSONString()
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(body);
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException("启动下游桩服务失败", e);
        }
    }

    private static void initJwtKeys() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair keyPair = generator.generateKeyPair();
            System.setProperty("jwt.private-key",
                    Base64.getEncoder().encodeToString(keyPair.getPrivate().getEncoded()));
            System.setProperty("jwt.public-key",
                    Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded()));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("生成测试用 JWT 密钥失败", e);
        }
    }
}
