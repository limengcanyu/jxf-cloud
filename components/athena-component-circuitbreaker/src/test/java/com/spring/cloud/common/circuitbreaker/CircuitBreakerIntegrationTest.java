package com.spring.cloud.common.circuitbreaker;

import com.spring.cloud.common.circuitbreaker.support.ResultFallbackFactory;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.context.annotation.Import;
import org.springframework.stereotype.Component;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.GetMapping;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 熔断集成测试：真实 Feign + 真实 HTTP 桩，验证「连续失败 → 熔断打开 → 不再打下游」。
 * <p>
 * 桩服务用 JDK 自带 HttpServer，不依赖 Docker；失败用 500 模拟，比关端口更可控。
 */
@SpringBootTest(classes = CircuitBreakerIntegrationTest.TestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "logging.file.name=target/logs/circuitbreaker-integration.log",
                "spring.cloud.openfeign.circuitbreaker.enabled=true",
                "athena.circuitbreaker.minimum-number-of-calls=2",
                "athena.circuitbreaker.sliding-window-size=2",
                "athena.circuitbreaker.failure-rate-threshold=50",
                "athena.circuitbreaker.wait-duration-in-open-state=60s",
                "athena.circuitbreaker.timeout=2s"
        })
class CircuitBreakerIntegrationTest {

    private static final AtomicInteger HITS = new AtomicInteger();

    private static final AtomicBoolean FAILING = new AtomicBoolean(false);

    private static final HttpServer STUB;

    private static final int PORT;

    static {
        try {
            STUB = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            STUB.createContext("/ping", exchange -> {
                HITS.incrementAndGet();
                if (FAILING.get()) {
                    byte[] body = "boom".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(500, body.length);
                    exchange.getResponseBody().write(body);
                } else {
                    byte[] body = "pong".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
                exchange.close();
            });
            STUB.start();
            PORT = STUB.getAddress().getPort();
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    @Autowired
    private StubClient stubClient;

    @DynamicPropertySource
    static void stubProperties(DynamicPropertyRegistry registry) {
        registry.add("stub.url", () -> "http://127.0.0.1:" + PORT);
    }

    @AfterAll
    static void stopStub() {
        STUB.stop(0);
    }

    @Test
    @DisplayName("下游连续失败后熔断打开，后续请求不再打到下游")
    void circuitOpensAndStopsCallingDownstream() {
        FAILING.set(false);
        assertThat(stubClient.ping()).isEqualTo("pong");

        FAILING.set(true);
        assertThat(stubClient.ping()).isEqualTo("DEGRADED");
        assertThat(stubClient.ping()).isEqualTo("DEGRADED");

        int hitsWhenOpened = HITS.get();
        assertThat(stubClient.ping()).isEqualTo("DEGRADED");
        assertThat(HITS.get()).isEqualTo(hitsWhenOpened);
    }

    /**
     * 最小测试应用：Feign 客户端 + 熔断自动装配。
     */
    @SpringBootConfiguration
    @EnableAutoConfiguration
    @EnableFeignClients(clients = StubClient.class)
    @Import(StubFallbackFactory.class)
    static class TestApplication {
    }

    @FeignClient(name = "stub", url = "${stub.url}", fallbackFactory = StubFallbackFactory.class)
    public interface StubClient {

        @GetMapping("/ping")
        String ping();
    }

    @Component
    static class StubFallbackFactory extends ResultFallbackFactory<StubClient> {

        @Override
        protected StubClient fallback(Throwable cause) {
            return () -> "DEGRADED";
        }
    }
}
