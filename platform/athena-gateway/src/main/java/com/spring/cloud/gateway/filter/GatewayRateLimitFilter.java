package com.spring.cloud.gateway.filter;

import com.spring.cloud.common.constant.TokenConst;
import com.spring.cloud.common.dto.Result;
import com.spring.cloud.gateway.config.GatewayRateLimitProperties;
import com.spring.cloud.gateway.support.GatewayRateLimiter;
import com.spring.cloud.gateway.util.ServerHttpUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;

/**
 * 网关层限流：在鉴权之后、路由转发之前按「用户优先、IP 兜底」的维度扣令牌。
 * <p>
 * Redis 不可用时放行（fail-open）：限流是保护手段，网关不该因为限流自己挂掉而拒绝所有流量。
 */
@Slf4j
public class GatewayRateLimitFilter implements GlobalFilter, Ordered {

    private static final AntPathMatcher PATH_MATCHER = new AntPathMatcher();

    private static final int FILTER_ORDER = -90;

    private static final String UNKNOWN_CLIENT = "unknown";

    private final GatewayRateLimiter rateLimiter;

    private final GatewayRateLimitProperties properties;

    public GatewayRateLimitFilter(GatewayRateLimiter rateLimiter, GatewayRateLimitProperties properties) {
        this.rateLimiter = rateLimiter;
        this.properties = properties;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        if (HttpMethod.OPTIONS.equals(request.getMethod()) || isExcluded(request.getURI().getPath())) {
            return chain.filter(exchange);
        }
        return rateLimiter.tryAcquire(resolveKey(request))
                .flatMap(allowed -> allowed ? chain.filter(exchange) : reject(exchange))
                .onErrorResume(e -> {
                    log.warn("网关限流执行失败，本次放行：{}", e.getMessage());
                    return chain.filter(exchange);
                });
    }

    /**
     * 已登录用户按 userId 限流，未登录（白名单接口）退化到客户端 IP。
     */
    private String resolveKey(ServerHttpRequest request) {
        String userId = request.getHeaders().getFirst(TokenConst.USER_ID);
        if (userId != null && !userId.isBlank()) {
            return "user:" + userId;
        }
        InetSocketAddress remote = request.getRemoteAddress();
        if (remote == null || remote.getAddress() == null) {
            return "ip:" + UNKNOWN_CLIENT;
        }
        return "ip:" + remote.getAddress().getHostAddress();
    }

    private boolean isExcluded(String path) {
        return properties.getExcludePaths().stream().anyMatch(pattern -> PATH_MATCHER.match(pattern, path));
    }

    private Mono<Void> reject(ServerWebExchange exchange) {
        exchange.getResponse().setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
        exchange.getResponse().getHeaders().set("Retry-After", "1");
        Result body = Result.builder()
                .code(String.valueOf(HttpStatus.TOO_MANY_REQUESTS.value()))
                .message("请求过于频繁，请稍后重试")
                .build();
        return ServerHttpUtil.writeResponse(exchange, body);
    }

    @Override
    public int getOrder() {
        // 晚于鉴权（-100），这样能拿到 claims 覆盖后的 userId；早于路由转发
        return FILTER_ORDER;
    }
}
