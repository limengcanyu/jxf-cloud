package com.spring.cloud.gateway;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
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
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 服务路由的真实链路：网关 → 负载均衡 → 下游。
 *
 * <p>下游用 JDK HttpServer 顶替，通过 {@code spring.cloud.discovery.client.simple.instances}
 * 把 {@code lb://spring-cloud-point-service} 指到桩端口，所以断言的是「请求到了哪个服务、
 * 到达时路径长什么样」——这正是路由表最容易写错的地方。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.application.name=athena-gateway-service-route-it",
        "eureka.client.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false",
        "spring.cloud.sentinel.enabled=false",
        "spring.cloud.sentinel.filter.enabled=false",
        "spring.main.allow-bean-definition-overriding=true",
        "athena.gateway.ratelimit.enabled=false",
        "athena.gateway.auth.whitelist[0]=/point/**",
        "athena.gateway.auth.whitelist[1]=/stock/**"
})
class GatewayServiceRouteIntegrationTest {

    private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();

    private static final AtomicReference<String> LAST_REQUEST = new AtomicReference<>("");

    private static final HttpServer DOWNSTREAM = startDownstream();

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void discoveryProperties(DynamicPropertyRegistry registry) {
        String uri = "http://localhost:" + DOWNSTREAM.getAddress().getPort();
        registry.add("spring.cloud.discovery.client.simple.instances.spring-cloud-point-service[0].uri", () -> uri);
        registry.add("spring.cloud.discovery.client.simple.instances.spring-cloud-stock-service[0].uri", () -> uri);
    }

    @AfterAll
    static void stopDownstream() {
        DOWNSTREAM.stop(0);
    }

    @BeforeEach
    void resetRecorder() {
        LAST_REQUEST.set("");
    }

    @Test
    @DisplayName("/point/** 转发到积分服务且路径原样保留")
    void forwardsPointPathAsIs() throws Exception {
        HttpResponse<String> response = send("GET", "/point/lot?pointCode=U1&limit=5");

        assertEquals(200, response.statusCode(), response.body());
        assertEquals("GET /point/lot?pointCode=U1&limit=5", LAST_REQUEST.get());
    }

    @Test
    @DisplayName("/stock/** 转发到库存服务且路径原样保留")
    void forwardsStockPathAsIs() throws Exception {
        HttpResponse<String> response = send("POST", "/stock/deduct");

        assertEquals(200, response.statusCode(), response.body());
        assertEquals("POST /stock/deduct", LAST_REQUEST.get());
    }

    @Test
    @DisplayName("没有配置路由的服务不被网关暴露")
    void unknownServiceIsNotRouted() throws Exception {
        HttpResponse<String> response = send("GET", "/alert/notify");

        assertEquals(404, response.statusCode());
        assertTrue(LAST_REQUEST.get().isEmpty() || LAST_REQUEST.get().startsWith("GET /probe"),
                "alert 没有对外路由，请求不该到达下游：" + LAST_REQUEST.get());
    }

    private HttpResponse<String> send(String method, String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, HttpRequest.BodyPublishers.noBody())
                .build();
        return HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static HttpServer startDownstream() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/", exchange -> {
                String query = exchange.getRequestURI().getRawQuery();
                LAST_REQUEST.set(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath()
                        + (query == null ? "" : "?" + query));
                byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/plain");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException("启动下游桩服务失败", e);
        }
    }
}
