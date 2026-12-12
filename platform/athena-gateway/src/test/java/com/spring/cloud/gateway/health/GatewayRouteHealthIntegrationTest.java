package com.spring.cloud.gateway.health;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实启动网关，确认 readiness 分组里带上了 {@code gatewayRoutes}：dev 配置有 order、user 两条路由，
 * 探针应返回 200 / UP。同时验证 liveness 分组没有跟着路由走。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.application.name=athena-gateway-readiness-it",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false",
        "spring.cloud.sentinel.enabled=false",
        "spring.cloud.sentinel.filter.enabled=false",
        "spring.main.allow-bean-definition-overriding=true",
        "athena.gateway.ratelimit.enabled=false"
})
@DisplayName("网关 readiness 含路由表检查")
class GatewayRouteHealthIntegrationTest {

    private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();

    @LocalServerPort
    private int port;

    private HttpResponse<String> get(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
        return HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    @DisplayName("有路由时 readiness 返回 200 且状态 UP")
    void readinessUpWhenRoutesConfigured() throws Exception {
        HttpResponse<String> response = get("/actuator/health/readiness");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"status\":\"UP\"");
    }

    @Test
    @DisplayName("路由诊断端点默认不暴露")
    void routesEndpointNotExposedByDefault() throws Exception {
        HttpResponse<String> response = get("/actuator/gateway-routes");

        // 端点 bean 已装配，但 exposure.include 里没有它：拓扑信息要运维显式打开
        assertThat(response.statusCode()).isEqualTo(404);
    }

    @Test
    @DisplayName("liveness 仍只看 livenessState")
    void livenessStaysUp() throws Exception {
        HttpResponse<String> response = get("/actuator/health/liveness");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"status\":\"UP\"");
    }
}
