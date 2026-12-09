package com.spring.cloud.gateway.filter;

import com.alibaba.fastjson2.JSON;
import com.spring.cloud.common.constant.RequestConst;
import com.spring.cloud.common.constant.TokenConst;
import com.spring.cloud.common.dto.Result;
import com.spring.cloud.gateway.config.AuthProperties;
import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.HttpHeaders;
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

    private final List<ServerWebExchange> passed = new ArrayList<>();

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
        AuthGlobalFilter filter = new AuthGlobalFilter(properties, token -> null);
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/order/list").build());

        filter.filter(exchange, chain()).block();

        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
        Result body = JSON.parseObject(exchange.getResponse().getBodyAsString().block(), Result.class);
        assertEquals("401", body.getCode());
        assertEquals("未登录或登录已过期", body.getMessage());
        assertTrue(passed.isEmpty());
    }

    @Test
    @DisplayName("token 无效返回 401")
    void invalidToken() {
        AuthGlobalFilter filter = new AuthGlobalFilter(properties, token -> null);
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/order/list").header(RequestConst.TOKEN, "bad-token").build());

        filter.filter(exchange, chain()).block();

        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
        assertTrue(passed.isEmpty());
    }

    @Test
    @DisplayName("校验通过后用 claims 覆盖客户端伪造的身份头")
    void rewriteIdentityHeaders() {
        AuthGlobalFilter filter = new AuthGlobalFilter(properties,
                token -> claims("T000001", "C000001", "U000001"));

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
    }

    @Test
    @DisplayName("白名单路径无需 token")
    void whitelist() {
        AuthGlobalFilter filter = new AuthGlobalFilter(properties, token -> null);
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/user/login").build());

        filter.filter(exchange, chain()).block();

        assertEquals(1, passed.size());
        assertNull(exchange.getResponse().getStatusCode());
    }
}
