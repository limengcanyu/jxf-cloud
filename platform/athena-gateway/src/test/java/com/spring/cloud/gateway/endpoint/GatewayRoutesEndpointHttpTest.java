package com.spring.cloud.gateway.endpoint;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 端点对外形态：显式把 {@code gateway-routes} 加进 exposure.include 之后，
 * {@code GET /actuator/gateway-routes} 能直接读到每条路由实际生效的超时。
 *
 * <p>这里关掉 discovery，所以 {@code lb://} 路由查不到实例数——正好覆盖「注册中心不可用时端点仍然可用」。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.application.name=athena-gateway-routes-endpoint-it",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false",
        "spring.cloud.sentinel.enabled=false",
        "spring.cloud.sentinel.filter.enabled=false",
        "spring.main.allow-bean-definition-overriding=true",
        "athena.gateway.ratelimit.enabled=false",
        // 运维显式打开：默认的 application.yml 不含 gateway-routes
        "management.endpoints.web.exposure.include=health,gateway-routes",
        "spring.cloud.gateway.server.webflux.httpclient.response-timeout=10s"
})
@DisplayName("路由诊断端点对外形态")
class GatewayRoutesEndpointHttpTest {

    private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void routeProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.cloud.gateway.server.webflux.routes[0].id", () -> "stock-service");
        registry.add("spring.cloud.gateway.server.webflux.routes[0].uri", () -> "lb://spring-cloud-stock-service");
        registry.add("spring.cloud.gateway.server.webflux.routes[0].predicates[0]", () -> "Path=/stock/**");
        registry.add("spring.cloud.gateway.server.webflux.routes[0].metadata.response-timeout", () -> "3000");
        registry.add("spring.cloud.gateway.server.webflux.routes[1].id", () -> "legacy-report");
        registry.add("spring.cloud.gateway.server.webflux.routes[1].uri", () -> "http://report.internal:8080");
        registry.add("spring.cloud.gateway.server.webflux.routes[1].predicates[0]", () -> "Path=/report/**");
    }

    @Test
    @DisplayName("暴露后能读到逐路由超时与全局兜底值")
    void exposesTimeoutPerRoute() throws Exception {
        HttpResponse<String> response = get("/actuator/gateway-routes");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body())
                .contains("\"globalTimeoutMillis\":10000")
                .contains("\"id\":\"stock-service\"")
                .contains("\"timeoutMillis\":3000")
                .contains("\"timeoutSource\":\"metadata\"");
    }

    @Test
    @DisplayName("没有 metadata 的路由报全局来源")
    void reportsGlobalSource() throws Exception {
        HttpResponse<String> response = get("/actuator/gateway-routes");

        assertThat(response.body())
                .contains("\"id\":\"legacy-report\"")
                .contains("\"timeoutSource\":\"global\"")
                .contains("\"serviceId\":null");
    }

    @Test
    @DisplayName("注册中心不可用时实例数降级，端点照样 200")
    void degradesWithoutDiscovery() throws Exception {
        HttpResponse<String> response = get("/actuator/gateway-routes");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"instanceCount\":null");
    }

    private HttpResponse<String> get(String path) {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
        for (int attempt = 1; ; attempt++) {
            try {
                return HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (ConnectException e) {
                if (attempt >= 30) {
                    throw new IllegalStateException("调用网关失败", e);
                }
                sleep();
            } catch (IOException e) {
                throw new IllegalStateException("调用网关失败", e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("调用网关被中断", e);
            }
        }
    }

    private static void sleep() {
        try {
            Thread.sleep(200L);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待网关启动被中断", interrupted);
        }
    }
}
