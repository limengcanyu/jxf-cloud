package com.spring.cloud.gateway.filter;

import com.spring.cloud.common.constant.RequestConst;
import com.spring.cloud.common.constant.TokenConst;
import com.spring.cloud.gateway.config.AuthProperties;
import com.spring.cloud.gateway.support.TokenVerifier;
import com.spring.cloud.gateway.util.ServerHttpUtil;
import io.jsonwebtoken.Claims;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.Map;

/**
 * 网关统一鉴权：校验 token，并用 claims 覆盖身份请求头，避免客户端伪造。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuthGlobalFilter implements GlobalFilter, Ordered {

    private static final AntPathMatcher PATH_MATCHER = new AntPathMatcher();

    private static final int FILTER_ORDER = -100;

    private final AuthProperties authProperties;

    private final TokenVerifier tokenVerifier;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();

        if (HttpMethod.OPTIONS.equals(request.getMethod()) || isWhitelisted(request.getURI().getPath())) {
            return chain.filter(exchange);
        }

        String token = request.getHeaders().getFirst(RequestConst.TOKEN);
        if (!StringUtils.hasText(token)) {
            return reject(exchange, HttpStatus.UNAUTHORIZED, "未登录或登录已过期");
        }

        Claims claims;
        try {
            claims = tokenVerifier.verify(token);
        } catch (IllegalStateException | IllegalArgumentException e) {
            log.error("token 校验异常，请检查 JWT_PUBLIC_KEY 配置", e);
            return reject(exchange, HttpStatus.INTERNAL_SERVER_ERROR, "登录校验暂不可用");
        }

        if (claims == null) {
            return reject(exchange, HttpStatus.UNAUTHORIZED, "未登录或登录已过期");
        }

        String userId = claims.get(TokenConst.USER_ID, String.class);
        if (!StringUtils.hasText(userId)) {
            return reject(exchange, HttpStatus.UNAUTHORIZED, "登录信息不完整");
        }

        ServerHttpRequest mutatedRequest = request.mutate()
                .headers(headers -> {
                    headers.remove(TokenConst.TENANT_ID);
                    headers.remove(TokenConst.COMPANY_ID);
                    headers.remove(TokenConst.USER_ID);
                    headers.remove(TokenConst.VERIFY_SIGNATURE);

                    setIfPresent(headers, TokenConst.TENANT_ID, claims.get(TokenConst.TENANT_ID, String.class));
                    setIfPresent(headers, TokenConst.COMPANY_ID, claims.get(TokenConst.COMPANY_ID, String.class));
                    headers.set(TokenConst.USER_ID, userId);
                    headers.set(TokenConst.VERIFY_SIGNATURE, TokenConst.VERIFY_SIGNATURE_SUCCESS);
                })
                .build();

        return chain.filter(exchange.mutate().request(mutatedRequest).build());
    }

    private static void setIfPresent(HttpHeaders headers, String name, String value) {
        if (StringUtils.hasText(value)) {
            headers.set(name, value);
        }
    }

    private boolean isWhitelisted(String path) {
        return authProperties.getWhitelist().stream().anyMatch(pattern -> PATH_MATCHER.match(pattern, path));
    }

    private Mono<Void> reject(ServerWebExchange exchange, HttpStatus status, String message) {
        exchange.getResponse().setStatusCode(status);

        Map<String, String> body = new HashMap<>();
        body.put("code", String.valueOf(status.value()));
        body.put("message", message);
        return ServerHttpUtil.writeResponse(exchange, body);
    }

    @Override
    public int getOrder() {
        // 早于路由转发执行，晚于读取请求体的过滤器
        return FILTER_ORDER;
    }
}
