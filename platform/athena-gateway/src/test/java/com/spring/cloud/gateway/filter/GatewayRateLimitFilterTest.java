package com.spring.cloud.gateway.filter;

import com.alibaba.fastjson2.JSON;
import com.spring.cloud.common.constant.TokenConst;
import com.spring.cloud.common.dto.Result;
import com.spring.cloud.gateway.config.GatewayRateLimitProperties;
import com.spring.cloud.gateway.support.GatewayRateLimiter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 网关限流过滤器：维度选择、拒绝响应、排除路径与 fail-open。
 */
class GatewayRateLimitFilterTest {

    private final GatewayRateLimitProperties properties = new GatewayRateLimitProperties();

    private final List<String> askedKeys = new ArrayList<>();

    private final List<ServerWebExchange> passed = new ArrayList<>();

    private GatewayFilterChain chain() {
        return exchange -> {
            passed.add(exchange);
            return Mono.empty();
        };
    }

    private GatewayRateLimitFilter filter(boolean allowed, boolean fail) {
        GatewayRateLimiter limiter = key -> {
            askedKeys.add(key);
            if (fail) {
                return Mono.error(new IllegalStateException("redis 连接失败"));
            }
            return Mono.just(allowed);
        };
        return new GatewayRateLimitFilter(limiter, properties);
    }

    @Test
    @DisplayName("已登录请求按 userId 限流")
    void keysByUserId() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/order/list")
                .header(TokenConst.USER_ID, "U000001").build());

        filter(true, false).filter(exchange, chain()).block();

        assertEquals(List.of("user:U000001"), askedKeys);
        assertEquals(1, passed.size());
    }

    @Test
    @DisplayName("无 userId 时退化到客户端 IP")
    void fallsBackToIp() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/user/login")
                .remoteAddress(new InetSocketAddress("10.1.2.3", 12345)).build());

        filter(true, false).filter(exchange, chain()).block();

        assertEquals(List.of("ip:10.1.2.3"), askedKeys);
    }

    @Test
    @DisplayName("超过额度返回 429，且不再转发")
    void rejectsWhenDenied() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/order/list")
                .header(TokenConst.USER_ID, "U000002").build());

        filter(false, false).filter(exchange, chain()).block();

        assertEquals(429, exchange.getResponse().getStatusCode().value());
        assertEquals("1", exchange.getResponse().getHeaders().getFirst("Retry-After"));
        Result body = JSON.parseObject(exchange.getResponse().getBodyAsString().block(), Result.class);
        assertEquals("429", body.getCode());
        assertEquals("请求过于频繁，请稍后重试", body.getMessage());
        assertTrue(passed.isEmpty());
    }

    @Test
    @DisplayName("排除路径不消耗令牌")
    void excludedPathSkipsLimiter() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/actuator/health").build());

        filter(false, false).filter(exchange, chain()).block();

        assertTrue(askedKeys.isEmpty());
        assertEquals(1, passed.size());
    }

    @Test
    @DisplayName("OPTIONS 预检不消耗令牌")
    void optionsSkipsLimiter() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.options("/order/list").build());

        filter(false, false).filter(exchange, chain()).block();

        assertTrue(askedKeys.isEmpty());
        assertEquals(1, passed.size());
    }

    @Test
    @DisplayName("限流器异常时放行，不把网关打死")
    void failsOpen() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/order/list")
                .header(TokenConst.USER_ID, "U000003").build());

        filter(false, true).filter(exchange, chain()).block();

        assertEquals(1, passed.size());
        assertNull(exchange.getResponse().getStatusCode());
    }

    @Test
    @DisplayName("过滤器排在鉴权之后")
    void orderIsAfterAuth() {
        assertEquals(-90, filter(true, false).getOrder());
    }
}
