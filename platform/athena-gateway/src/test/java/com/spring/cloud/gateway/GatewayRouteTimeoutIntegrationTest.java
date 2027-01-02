package com.spring.cloud.gateway;

import com.spring.cloud.gateway.support.DownstreamFailureMetrics;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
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
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 路由级超时：带 {@code metadata.response-timeout} 的路由按自己的值超时，没带的路由退回全局值。
 *
 * <p>两条路由指向同一个睡 2s 的桩：全局给 5s，所以「没带 metadata」那条必须成功；
 * 带了 300ms 的那条必须 504，且耗时明显小于 2s——如果 per-route 没生效，
 * 它会等到桩返回，用例就变成 200 而不是 504。</p>
 *
 * <p>桩延迟取 2s 而不是贴近超时值的 800ms，是给机器抖动留余量：超时任务是排到 Netty 事件循环上执行的，
 * 首次请求还要付类加载/连接初始化的钱，量出 900ms 并不代表 per-route 没生效。判据因此改成
 * 「早于桩返回 1.5s 以上」（300ms 超时 + 1.2s 余量），语义不变但不再被调度抖动误杀。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.application.name=athena-gateway-route-timeout-it",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false",
        "spring.cloud.sentinel.enabled=false",
        "spring.cloud.sentinel.filter.enabled=false",
        "spring.main.allow-bean-definition-overriding=true",
        "athena.gateway.ratelimit.enabled=false",
        "athena.gateway.auth.whitelist[0]=/fast/**",
        "athena.gateway.auth.whitelist[1]=/default/**",
        // 全局兜底 5s：比桩的 2s 宽，所以「没带 metadata」的路由不会被全局值杀掉
        "spring.cloud.gateway.server.webflux.httpclient.response-timeout=5s"
})
class GatewayRouteTimeoutIntegrationTest {

    private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();

    private static final long STUB_DELAY_MILLIS = 2_000L;

    /**
     * 带 metadata 那条路由的 response-timeout，和判定「确实提前返回」的上限。
     *
     * <p>上限不贴着 300ms：超时任务排在事件循环上，冷启动/机器负载会让它晚触发几百毫秒，
     * 但「远早于桩返回」足以证明 per-route 生效。留 1.2s 余量后仍比桩早 500ms。</p>
     */
    private static final long ROUTE_TIMEOUT_MILLIS = 300L;

    private static final long ELAPSED_LIMIT_MILLIS = 1_500L;

    private static final HttpServer SLOW = startStub(STUB_DELAY_MILLIS);

    @LocalServerPort
    private int port;

    @Autowired
    private MeterRegistry meterRegistry;

    @DynamicPropertySource
    static void routeProperties(DynamicPropertyRegistry registry) {
        String uri = "http://localhost:" + SLOW.getAddress().getPort();
        registry.add("spring.cloud.gateway.server.webflux.routes[0].id", () -> "fast-api");
        registry.add("spring.cloud.gateway.server.webflux.routes[0].uri", () -> uri);
        registry.add("spring.cloud.gateway.server.webflux.routes[0].predicates[0]", () -> "Path=/fast/**");
        registry.add("spring.cloud.gateway.server.webflux.routes[0].metadata.response-timeout", () -> "300");
        registry.add("spring.cloud.gateway.server.webflux.routes[1].id", () -> "default-api");
        registry.add("spring.cloud.gateway.server.webflux.routes[1].uri", () -> uri);
        registry.add("spring.cloud.gateway.server.webflux.routes[1].predicates[0]", () -> "Path=/default/**");
    }

    @AfterAll
    static void stopStub() {
        SLOW.stop(0);
    }

    @Test
    @DisplayName("带 metadata.response-timeout=300 的路由按自己的值 504，不等桩的 2s")
    void perRouteTimeoutWins() {
        // 先打一发热身：路由/连接池/超时过滤器都初始化好，免得把冷启动时间算进第二次的耗时里
        assertEquals(504, get("/fast/hello").statusCode(), "热身请求就该 504");

        double before = timeoutCount("fast-api");

        long start = System.nanoTime();
        HttpResponse<String> response = get("/fast/hello");
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;

        assertEquals(504, response.statusCode(), response.body());
        assertTrue(elapsedMillis < ELAPSED_LIMIT_MILLIS,
                "应该在路由超时点（" + ROUTE_TIMEOUT_MILLIS + "ms）附近就返回，实际耗时 " + elapsedMillis
                        + "ms，上限 " + ELAPSED_LIMIT_MILLIS + "ms（桩要睡 " + STUB_DELAY_MILLIS + "ms）");
        assertEquals(before + 1, timeoutCount("fast-api"), "超时要记到这条路由上");
    }

    @Test
    @DisplayName("没带 metadata 的路由退回全局 5s：同一个桩能正常返回")
    void routeWithoutMetadataUsesGlobal() {
        double before = timeoutCount("default-api");

        HttpResponse<String> response = get("/default/hello");

        assertEquals(200, response.statusCode(), response.body());
        assertEquals("{\"status\":\"ok\"}", response.body());
        assertEquals(before, timeoutCount("default-api"), "成功调用不该有超时计数");
    }

    private double timeoutCount(String route) {
        Counter counter = meterRegistry.find(DownstreamFailureMetrics.NAME)
                .tag("type", "timeout").tag("route", route).counter();
        return counter == null ? 0.0 : counter.count();
    }

    private HttpResponse<String> get(String path) {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
        for (int attempt = 1; ; attempt++) {
            try {
                return HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (java.net.ConnectException e) {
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

    private static HttpServer startStub(long delayMillis) {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/", exchange -> {
                try {
                    Thread.sleep(delayMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                byte[] bytes = "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(bytes);
                }
            });
            server.setExecutor(Executors.newCachedThreadPool());
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException("启动桩服务失败", e);
        }
    }
}
