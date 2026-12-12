package com.spring.cloud.gateway.filter;

import com.alibaba.fastjson2.JSON;
import com.spring.cloud.common.constant.RequestConst;
import com.spring.cloud.common.constant.TokenConst;
import com.spring.cloud.common.dto.Result;
import com.spring.cloud.gateway.config.AuthProperties;
import com.spring.cloud.gateway.support.AuthWhitelistMetrics;
import com.spring.cloud.gateway.support.TokenVerifier;
import io.jsonwebtoken.Claims;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AuthGlobalFilterTest {

    private final AuthProperties properties = new AuthProperties();

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final AuthWhitelistMetrics whitelistMetrics = new AuthWhitelistMetrics(registry);

    private final List<ServerWebExchange> passed = new ArrayList<>();

    private AuthGlobalFilter filter(TokenVerifier verifier) {
        return new AuthGlobalFilter(properties, verifier, whitelistMetrics);
    }

    private GatewayFilterChain chain() {
        return exchange -> {
            passed.add(exchange);
            return Mono.empty();
        };
    }

    private static Claims claims(String tenantId, String companyId, String userId) {
        Claims claims = mock(Claims.class);
        when(claims.get(TokenConst.TENANT_ID, String.class)).thenReturn(tenantId);
        when(claims.get(TokenConst.COMPANY_ID, String.class)).thenReturn(companyId);
        when(claims.get(TokenConst.USER_ID, String.class)).thenReturn(userId);
        return claims;
    }

    @Test
    @DisplayName("缺少 token 返回 401")
    void missingToken() {
        AuthGlobalFilter filter = filter(token -> null);
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/order/list").build());

        filter.filter(exchange, chain()).block();

        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
        Result body = JSON.parseObject(exchange.getResponse().getBodyAsString().block(), Result.class);
        assertEquals("401", body.getCode());
        assertEquals("未登录或登录已过期", body.getMessage());
        assertTrue(passed.isEmpty());
        assertNoWhitelistSeries();
    }

    @Test
    @DisplayName("token 无效返回 401")
    void invalidToken() {
        AuthGlobalFilter filter = filter(token -> null);
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/order/list").header(RequestConst.TOKEN, "bad-token").build());

        filter.filter(exchange, chain()).block();

        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
        assertTrue(passed.isEmpty());
    }

    @Test
    @DisplayName("校验通过后用 claims 覆盖客户端伪造的身份头")
    void rewriteIdentityHeaders() {
        AuthGlobalFilter filter = filter(token -> claims("T000001", "C000001", "U000001"));

        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest
                .get("/order/list")
                .header(RequestConst.TOKEN, "valid-token")
                .header(TokenConst.TENANT_ID, "HACK")
                .header(TokenConst.COMPANY_ID, "HACK")
                .header(TokenConst.USER_ID, "HACK")
                .header(TokenConst.VERIFY_SIGNATURE, "failed")
                .build());

        filter.filter(exchange, chain()).block();

        assertEquals(1, passed.size());
        HttpHeaders headers = passed.get(0).getRequest().getHeaders();
        assertEquals(List.of("T000001"), headers.get(TokenConst.TENANT_ID));
        assertEquals(List.of("C000001"), headers.get(TokenConst.COMPANY_ID));
        assertEquals(List.of("U000001"), headers.get(TokenConst.USER_ID));
        assertEquals(List.of(TokenConst.VERIFY_SIGNATURE_SUCCESS), headers.get(TokenConst.VERIFY_SIGNATURE));
        assertNull(exchange.getResponse().getStatusCode());
        assertNoWhitelistSeries();
    }

    @Test
    @DisplayName("白名单路径无需 token")
    void whitelist() {
        AuthGlobalFilter filter = filter(token -> null);
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/user/login").build());

        filter.filter(exchange, chain()).block();

        assertEquals(1, passed.size());
        assertNull(exchange.getResponse().getStatusCode());
    }

    @Test
    @DisplayName("命中白名单时计数，标签是配置项而不是请求路径")
    void countsWhitelistedPattern() {
        AuthGlobalFilter filter = filter(token -> null);
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/actuator/health/readiness").build());

        filter.filter(exchange, chain()).block();

        assertEquals(1, passed.size());
        assertEquals(1.0, whitelistCount("/actuator/**"), "标签应是配置项 /actuator/**");
        assertEquals(0, registry.find(AuthWhitelistMetrics.NAME)
                .tag("pattern", "/actuator/health/readiness").counters().size(),
                "请求路径不能成为标签值，否则 series 无界");
    }

    @Test
    @DisplayName("同一配置项被命中多次累加到同一个 Counter")
    void accumulatesSamePattern() {
        AuthGlobalFilter filter = filter(token -> null);

        for (int i = 0; i < 3; i++) {
            filter.filter(MockServerWebExchange.from(
                    MockServerHttpRequest.get("/actuator/health").build()), chain()).block();
        }

        assertEquals(3.0, whitelistCount("/actuator/**"));
        assertEquals(1, registry.find(AuthWhitelistMetrics.NAME).counters().size(), "只该有一条 series");
    }

    @Test
    @DisplayName("OPTIONS 预检放行但不计数：它频繁且与名单条目无关")
    void preflightIsNotCounted() {
        AuthGlobalFilter filter = filter(token -> {
            throw new AssertionError("预检不该验 token");
        });
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.method(HttpMethod.OPTIONS, "/order/placeOrder").build());

        filter.filter(exchange, chain()).block();

        assertEquals(1, passed.size(), "预检必须放行");
        assertNoWhitelistSeries();
    }

    private double whitelistCount(String pattern) {
        var counter = registry.find(AuthWhitelistMetrics.NAME).tag("pattern", pattern).counter();
        return counter == null ? 0.0 : counter.count();
    }

    private void assertNoWhitelistSeries() {
        assertEquals(0, registry.find(AuthWhitelistMetrics.NAME).counters().size(),
                "不该产生任何白名单 series");
    }
}
