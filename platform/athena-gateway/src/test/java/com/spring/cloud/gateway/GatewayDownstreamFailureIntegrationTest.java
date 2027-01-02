package com.spring.cloud.gateway;

import com.alibaba.fastjson2.JSONObject;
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
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 下游不可用时的统一响应：连不上 503、等不到 504、业务 5xx 原样透传、未知路径 404。
 *
 * <p>真实 Netty 网关 + JDK HttpServer 桩。连不上用的是「先 bind(0) 拿号再关掉」的端口，
 * 这样端口确定没人监听，且不会恰好撞上别的进程。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.application.name=athena-gateway-downstream-it",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false",
        "spring.cloud.sentinel.enabled=false",
        "spring.cloud.sentinel.filter.enabled=false",
        "spring.main.allow-bean-definition-overriding=true",
        "athena.gateway.ratelimit.enabled=false",
        // 三个前缀都免鉴权：本用例只验转发失败，不掺鉴权
        "athena.gateway.auth.whitelist[0]=/dead/**",
        "athena.gateway.auth.whitelist[1]=/slow/**",
        "athena.gateway.auth.whitelist[2]=/broken/**",
        // 桩故意慢 1 秒，这里 300ms 就能稳定触发 504，不用等半分钟
        "spring.cloud.gateway.server.webflux.httpclient.response-timeout=300ms"
})
class GatewayDownstreamFailureIntegrationTest {

    private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();

    private static final int DEAD_PORT = freePort();

    private static final HttpServer SLOW = startStub(1000);

    private static final HttpServer BROKEN = startStub(0);

    @LocalServerPort
    private int port;

    @Autowired
    private MeterRegistry meterRegistry;

    @DynamicPropertySource
    static void routeProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.cloud.gateway.server.webflux.routes[0].id", () -> "dead-api");
        registry.add("spring.cloud.gateway.server.webflux.routes[0].uri",
                () -> "http://localhost:" + DEAD_PORT);
        registry.add("spring.cloud.gateway.server.webflux.routes[0].predicates[0]", () -> "Path=/dead/**");
        registry.add("spring.cloud.gateway.server.webflux.routes[1].id", () -> "slow-api");
        registry.add("spring.cloud.gateway.server.webflux.routes[1].uri",
                () -> "http://localhost:" + SLOW.getAddress().getPort());
        registry.add("spring.cloud.gateway.server.webflux.routes[1].predicates[0]", () -> "Path=/slow/**");
        registry.add("spring.cloud.gateway.server.webflux.routes[2].id", () -> "broken-api");
        registry.add("spring.cloud.gateway.server.webflux.routes[2].uri",
                () -> "http://localhost:" + BROKEN.getAddress().getPort());
        registry.add("spring.cloud.gateway.server.webflux.routes[2].predicates[0]", () -> "Path=/broken/**");
    }

    @AfterAll
    static void stopStubs() {
        SLOW.stop(0);
        BROKEN.stop(0);
    }

    @Test
    @DisplayName("下游端口没人监听：503 + Result 结构，不再返回 Spring 默认错误体")
    void refusedConnectionBecomes503() {
        double before = unavailableCount();

        HttpResponse<String> response = get("/dead/hello");

        assertEquals(503, response.statusCode(), response.body());
        JSONObject body = JSONObject.parseObject(response.body());
        assertEquals("503", body.getString("code"));
        assertEquals("下游服务不可用，请稍后重试", body.getString("message"));
        assertTrue(!response.body().contains("timestamp"), "不该再出现 Spring 默认错误体的字段：" + response.body());
        assertEquals(before + 1, unavailableCount(), "连不上必须计数，否则监控上看不出入口在往哪甩 503");
        assertTrue(routeFailureCount("unavailable", "dead-api") > 0,
                "计数要落在具体路由上，否则 per-route 告警没有数据可用");
    }

    @Test
    @DisplayName("下游应答应答慢于 response-timeout：504 + Result 结构")
    void slowDownstreamBecomes504() {
        double before = timeoutCount();

        HttpResponse<String> response = get("/slow/hello");

        assertEquals(504, response.statusCode(), response.body());
        JSONObject body = JSONObject.parseObject(response.body());
        assertEquals("504", body.getString("code"));
        assertEquals("下游服务响应超时，请稍后重试", body.getString("message"));
        assertEquals(before + 1, timeoutCount());
        assertTrue(routeFailureCount("timeout", "slow-api") > 0, "超时要能看出是哪条路由");
    }

    @Test
    @DisplayName("下游自己返回 500：原样透传，不能改写成 503")
    void business500IsPassedThrough() {
        double unavailableBefore = unavailableCount();
        double timeoutBefore = timeoutCount();

        HttpResponse<String> response = get("/broken/hello");

        assertEquals(500, response.statusCode());
        assertEquals("{\"error\":\"boom\"}", response.body(), "下游的业务错误体归下游负责");
        assertEquals(unavailableBefore, unavailableCount(), "业务 5xx 不算「下游不可用」");
        assertEquals(timeoutBefore, timeoutCount());
    }

    @Test
    @DisplayName("路由没匹配上：404 原样返回，异常处理器没被换掉")
    void unknownPathStays404() {
        HttpResponse<String> response = get("/nowhere/hello");

        assertEquals(404, response.statusCode());
    }

    private double unavailableCount() {
        return failureCount("unavailable");
    }

    private double timeoutCount() {
        return failureCount("timeout");
    }

    /**
     * 指标带 route 标签后没法再按 type 精确取一个 Counter，这里按 type 求和。
     */
    private double failureCount(String type) {
        return meterRegistry.find(DownstreamFailureMetrics.NAME).tag("type", type).counters().stream()
                .mapToDouble(Counter::count)
                .sum();
    }

    private double routeFailureCount(String type, String route) {
        Counter counter = meterRegistry.find(DownstreamFailureMetrics.NAME)
                .tag("type", type).tag("route", route).counter();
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

    /**
     * 拿一个确定没人监听的端口：让内核分配再立刻关掉。
     */
    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException("分配空闲端口失败", e);
        }
    }

    /**
     * 桩：{@code delayMillis=0} 时返回 500，否则睡够时间再返回 200。
     */
    private static HttpServer startStub(long delayMillis) {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/", exchange -> {
                if (delayMillis > 0) {
                    try {
                        Thread.sleep(delayMillis);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                boolean broken = delayMillis == 0;
                byte[] bytes = (broken ? "{\"error\":\"boom\"}" : "{\"status\":\"ok\"}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(broken ? 500 : 200, bytes.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(bytes);
                }
            });
            server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException("启动桩服务失败", e);
        }
    }
}
