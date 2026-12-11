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
 * 切到 {@code empty-routes} profile（测试资源里把 {@code routes} 覆盖成空列表），
 * 验证 readiness 会转成 503 —— 即「进程活着但没有路由」的网关不会继续接流量。
 *
 * <p>liveness 不跟着 DOWN：路由表为空是配置问题，重启解决不了，只会让入口反复重启。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.profiles.active=empty-routes",
        "spring.application.name=athena-gateway-empty-routes-it",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false",
        "spring.cloud.sentinel.enabled=false",
        "spring.cloud.sentinel.filter.enabled=false",
        "spring.main.allow-bean-definition-overriding=true",
        "athena.gateway.ratelimit.enabled=false"
})
@DisplayName("路由表为空时 readiness 转 503")
class GatewayRouteHealthEmptyRoutesIntegrationTest {

    private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();

    @LocalServerPort
    private int port;

    private HttpResponse<String> get(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
        return HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    @DisplayName("空路由表 → readiness 503 DOWN，liveness 仍 200 UP")
    void readinessDownWhenNoRoutes() throws Exception {
        HttpResponse<String> readiness = get("/actuator/health/readiness");
        assertThat(readiness.statusCode()).isEqualTo(503);
        assertThat(readiness.body()).contains("\"status\":\"DOWN\"");

        HttpResponse<String> liveness = get("/actuator/health/liveness");
        assertThat(liveness.statusCode()).isEqualTo(200);
        assertThat(liveness.body()).contains("\"status\":\"UP\"");
    }
}
