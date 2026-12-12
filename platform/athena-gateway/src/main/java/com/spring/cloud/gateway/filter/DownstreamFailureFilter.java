package com.spring.cloud.gateway.filter;

import com.spring.cloud.common.dto.Result;
import com.spring.cloud.gateway.support.DownstreamFailureMetrics;
import com.spring.cloud.gateway.util.ServerHttpUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.util.concurrent.TimeoutException;

/**
 * 下游不可用时把 Spring 默认错误体换成统一的 {@code Result}。
 *
 * <p>挂在最内层（{@link Ordered#LOWEST_PRECEDENCE}），{@code chain.filter} 正好包住路由转发，
 * 只接管「请求没送达 / 没等到响应」，下游自己返回的 4xx/5xx 原样透传——把业务 500 改写成 503
 * 会让前端分不清「参数错了」还是「服务挂了」。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DownstreamFailureFilter implements GlobalFilter, Ordered {

    private final DownstreamFailureMetrics metrics;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        return chain.filter(exchange).onErrorResume(error -> handle(exchange, error));
    }

    private Mono<Void> handle(ServerWebExchange exchange, Throwable error) {
        if (exchange.getResponse().isCommitted()) {
            // 响应头已经写出去了，再改状态码只会把原始错误盖成 IllegalStateException
            return Mono.error(error);
        }
        Failure failure = classify(error);
        if (failure == null) {
            return Mono.error(error);
        }

        String path = exchange.getRequest().getURI().getPath();
        String route = routeId(exchange);
        log.warn("下游调用失败，已转成 {}：route={} path={} {}", failure.status.value(), route, path,
                rootMessage(error));
        record(failure, route);

        exchange.getResponse().setStatusCode(failure.status);
        Result body = Result.builder()
                .code(String.valueOf(failure.status.value()))
                .message(failure.message)
                .build();
        return ServerHttpUtil.writeResponse(exchange, body);
    }

    private void record(Failure failure, String route) {
        if (failure == Failure.TIMEOUT) {
            metrics.recordTimeout(route);
        } else {
            metrics.recordUnavailable(route);
        }
    }

    /**
     * 路由 id：{@code RoutePredicateHandlerMapping} 在进入过滤器链之前写入属性，
     * 极端情况下（还没匹配到路由就失败）取不到，交给指标类记成 {@code unknown}。
     */
    private static String routeId(ServerWebExchange exchange) {
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        return route == null ? null : route.getId();
    }

    /**
     * 沿 cause 链判断。Netty 的异常常被包两三层（{@code AnnotatedConnectException}、
     * {@code ReadTimeoutException}），只看最外层会漏。
     */
    private Failure classify(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof ConnectException || current instanceof UnknownHostException) {
                return Failure.UNAVAILABLE;
            }
            if (current instanceof TimeoutException || current.getClass().getSimpleName().contains("Timeout")) {
                // io.netty.handler.timeout.ReadTimeoutException 不继承 java.util.concurrent.TimeoutException
                return Failure.TIMEOUT;
            }
            if (current instanceof ResponseStatusException statusException) {
                int code = statusException.getStatusCode().value();
                if (code == HttpStatus.BAD_GATEWAY.value() || code == HttpStatus.SERVICE_UNAVAILABLE.value()) {
                    return Failure.UNAVAILABLE;
                }
                if (code == HttpStatus.GATEWAY_TIMEOUT.value()) {
                    return Failure.TIMEOUT;
                }
            }
            Throwable cause = current.getCause();
            current = cause == current ? null : cause;
        }
        return null;
    }

    private String rootMessage(Throwable error) {
        Throwable root = error;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getClass().getSimpleName() + ": " + root.getMessage();
    }

    @Override
    public int getOrder() {
        // 最内层：包住 NettyRoutingFilter（MAX_VALUE - 1），同时不碰鉴权/限流自己写的响应
        return Ordered.LOWEST_PRECEDENCE;
    }

    private enum Failure {

        UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "下游服务不可用，请稍后重试"),

        TIMEOUT(HttpStatus.GATEWAY_TIMEOUT, "下游服务响应超时，请稍后重试");

        private final HttpStatus status;

        private final String message;

        Failure(HttpStatus status, String message) {
            this.status = status;
            this.message = message;
        }
    }
}
