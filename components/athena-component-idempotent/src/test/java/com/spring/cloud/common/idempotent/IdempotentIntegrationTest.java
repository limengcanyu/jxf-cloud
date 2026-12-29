package com.spring.cloud.common.idempotent;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.spring.cloud.common.dto.Result;
import com.spring.cloud.common.idempotent.annotation.Idempotent;
import com.spring.cloud.common.idempotent.enums.IdempotentType;
import com.spring.cloud.common.idempotent.service.IdempotentTokenService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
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
 * 端到端集成测试：真实 Spring 上下文 + 真实 Redis + 真实 HTTP。
 * <p>
 * 断言的是状态码与响应体，验证「注解 → 切面 → Redis → 统一异常处理」整条链路，而不是切面内部方法。
 */
@Testcontainers
@SpringBootTest(classes = IdempotentIntegrationTest.TestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "logging.file.name=target/logs/idempotent-integration.log",
                "athena.idempotent.default-ttl=5s"
        })
class IdempotentIntegrationTest {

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
    @DisplayName("同参数连续提交：第一次 200，第二次 409")
    void duplicateRequestRejected() throws IOException, InterruptedException {
        HttpResponse<String> first = post("/orders?orderNo=A100", null);
        HttpResponse<String> second = post("/orders?orderNo=A100", null);

        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(code(first)).isEqualTo(Result.SUCCESS_CODE);
        assertThat(second.statusCode()).isEqualTo(409);
        assertThat(code(second)).isEqualTo("409");
        assertThat(message(second)).isEqualTo("重复提交，请稍后再试");
    }

    @Test
    @DisplayName("不同参数各自放行")
    void differentParameterPasses() throws IOException, InterruptedException {
        assertThat(post("/orders?orderNo=B100", null).statusCode()).isEqualTo(200);
        assertThat(post("/orders?orderNo=B101", null).statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("令牌模式：取令牌后提交成功，同一令牌再用返回 409")
    void tokenSubmitOnce() throws IOException, InterruptedException {
        HttpResponse<String> issued = get("/orders/token");
        assertThat(issued.statusCode()).isEqualTo(200);
        String token = data(issued);
        assertThat(token).isNotBlank();

        HttpResponse<String> first = post("/orders/token", token);
        HttpResponse<String> second = post("/orders/token", token);

        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(second.statusCode()).isEqualTo(409);
        assertThat(message(second)).isEqualTo("重复提交，请稍后再试");
    }

    @Test
    @DisplayName("去重窗口过期后同一参数重新放行")
    void ttlExpiryAllowsRetry() throws IOException, InterruptedException {
        assertThat(post("/orders/short-ttl?orderNo=C100", null).statusCode()).isEqualTo(200);
        assertThat(post("/orders/short-ttl?orderNo=C100", null).statusCode()).isEqualTo(409);

        Thread.sleep(1200);

        assertThat(post("/orders/short-ttl?orderNo=C100", null).statusCode()).isEqualTo(200);
    }

    private HttpResponse<String> post(String path, String token) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.noBody());
        if (token != null) {
            builder.header("X-Idempotency-Key", token);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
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

    private String data(HttpResponse<String> response) {
        return body(response).getString("data");
    }

    private JSONObject body(HttpResponse<String> response) {
        return JSON.parseObject(response.body());
    }

    /**
     * 最小测试应用：只要 Web + 幂等自动装配，不引入注册中心、数据库等无关依赖。
     */
    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import(DemoController.class)
    static class TestApplication {
    }

    /**
     * 演示控制器：等价于业务里给下单接口加一行注解。
     */
    @RestController
    static class DemoController {

        private final IdempotentTokenService idempotentTokenService;

        @Autowired
        DemoController(IdempotentTokenService idempotentTokenService) {
            this.idempotentTokenService = idempotentTokenService;
        }

        @PostMapping("/orders")
        @Idempotent(key = "#orderNo")
        public Result create(@RequestParam("orderNo") String orderNo) {
            return ok(orderNo);
        }

        @PostMapping("/orders/short-ttl")
        @Idempotent(key = "#orderNo", ttlSeconds = 1)
        public Result createShortTtl(@RequestParam("orderNo") String orderNo) {
            return ok(orderNo);
        }

        @GetMapping("/orders/token")
        public Result token() {
            return ok(idempotentTokenService.issue());
        }

        @PostMapping("/orders/token")
        @Idempotent(type = IdempotentType.TOKEN, key = "#token")
        public Result submitWithToken(@RequestHeader("X-Idempotency-Key") String token) {
            return ok(token);
        }

        private Result ok(Object data) {
            return Result.builder().code(Result.SUCCESS_CODE).data(data).build();
        }
    }
}
