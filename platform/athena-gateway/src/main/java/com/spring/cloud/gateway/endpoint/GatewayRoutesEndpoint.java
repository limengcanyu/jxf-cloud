package com.spring.cloud.gateway.endpoint;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.cloud.client.discovery.ReactiveDiscoveryClient;
import org.springframework.cloud.gateway.config.HttpClientProperties;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Duration;
import java.util.List;

/**
 * 路由诊断端点，id 为 {@code gateway-routes}，即 {@code /actuator/gateway-routes}。
 *
 * <p>回答排障时最先要看的两个问题：这条路由<b>实际生效的超时</b>是多少（metadata 覆盖还是全局兜底），
 * 以及 {@code lb://} 路由背后<b>注册中心里还有几个实例</b>。</p>
 *
 * <p>只读，不触发路由重建；默认装配但**不写进** {@code management.endpoints.web.exposure.include}：
 * 它列出内网服务名与实例数，属于拓扑信息，要开由运维显式打开。</p>
 */
@Slf4j
@Endpoint(id = "gateway-routes")
public class GatewayRoutesEndpoint {

    /**
     * 与 {@code NettyRoutingFilter} 读的是同一个 metadata 键，单位毫秒。
     */
    private static final String RESPONSE_TIMEOUT_ATTR = "response-timeout";

    /**
     * 查实例数的最长等待：注册中心抖动时不能把诊断端点变成卡住的端点。
     */
    private static final Duration DISCOVERY_TIMEOUT = Duration.ofSeconds(2);

    private static final String SOURCE_METADATA = "metadata";

    private static final String SOURCE_GLOBAL = "global";

    private static final String SOURCE_NONE = "none";

    private final RouteLocator routeLocator;

    private final ObjectProvider<ReactiveDiscoveryClient> discoveryClient;

    private final HttpClientProperties httpClientProperties;

    public GatewayRoutesEndpoint(RouteLocator routeLocator, ObjectProvider<ReactiveDiscoveryClient> discoveryClient,
                                 HttpClientProperties httpClientProperties) {
        this.routeLocator = routeLocator;
        this.discoveryClient = discoveryClient;
        this.httpClientProperties = httpClientProperties;
    }

    /**
     * 逐路由列出超时与实例数。
     */
    @ReadOperation
    public Mono<RoutesView> routes() {
        Duration globalTimeout = httpClientProperties.getResponseTimeout();
        return routeLocator.getRoutes()
                .concatMap(route -> view(route, globalTimeout))
                .collectList()
                .map(views -> new RoutesView(globalTimeout == null ? null : globalTimeout.toMillis(), views));
    }

    private Mono<RouteView> view(Route route, Duration globalTimeout) {
        Timeout timeout = resolveTimeout(route, globalTimeout);
        URI uri = route.getUri();
        String serviceId = serviceIdOf(uri);
        if (serviceId == null) {
            return Mono.just(new RouteView(route.getId(), uri.toString(), route.getOrder(), timeout.millis(),
                    timeout.source(), null, null, null));
        }
        ReactiveDiscoveryClient client = discoveryClient.getIfAvailable();
        if (client == null) {
            return Mono.just(new RouteView(route.getId(), uri.toString(), route.getOrder(), timeout.millis(),
                    timeout.source(), serviceId, null, "没有 ReactiveDiscoveryClient，查不到实例数"));
        }
        return client.getInstances(serviceId)
                .collectList()
                .timeout(DISCOVERY_TIMEOUT)
                .map(instances -> new RouteView(route.getId(), uri.toString(), route.getOrder(), timeout.millis(),
                        timeout.source(), serviceId, instances.size(), null))
                .onErrorResume(error -> {
                    log.debug("查实例数失败：route={}, service={}, error={}", route.getId(), serviceId,
                            error.toString());
                    return Mono.just(new RouteView(route.getId(), uri.toString(), route.getOrder(), timeout.millis(),
                            timeout.source(), serviceId, null, describe(error)));
                });
    }

    /**
     * 与 {@code NettyRoutingFilter#getResponseTimeout} 保持同一套规则：metadata 有键就用它，
     * 负数/非法值等于「不设超时」而不回退全局；没有键才用全局值。
     */
    private Timeout resolveTimeout(Route route, Duration globalTimeout) {
        if (route.getMetadata().containsKey(RESPONSE_TIMEOUT_ATTR)) {
            Long millis = toLong(route.getMetadata().get(RESPONSE_TIMEOUT_ATTR));
            if (millis != null && millis >= 0) {
                return new Timeout(millis, SOURCE_METADATA);
            }
            return new Timeout(null, SOURCE_NONE);
        }
        if (globalTimeout != null) {
            return new Timeout(globalTimeout.toMillis(), SOURCE_GLOBAL);
        }
        return new Timeout(null, SOURCE_NONE);
    }

    private static Long toLong(Object raw) {
        if (raw instanceof Number number) {
            return number.longValue();
        }
        if (raw == null) {
            return null;
        }
        try {
            return Long.parseLong(raw.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 只认 {@code lb://}（含 {@code lb:ws://}）：其余路由是直连地址，没有「实例数」这个概念。
     */
    private static String serviceIdOf(URI uri) {
        if (uri == null || uri.getScheme() == null || !uri.getScheme().startsWith("lb")) {
            return null;
        }
        String authority = uri.getAuthority();
        if (authority == null || authority.isBlank()) {
            return null;
        }
        return authority;
    }

    private static String describe(Throwable error) {
        String message = error.getMessage() == null ? "" : ": " + error.getMessage();
        return error.getClass().getSimpleName() + message;
    }

    private record Timeout(Long millis, String source) {
    }

    /**
     * 顶层视图：全局超时加逐路由明细。
     */
    public record RoutesView(Long globalTimeoutMillis, List<RouteView> routes) {
    }

    /**
     * 单条路由：超时是实际生效值，实例数来自注册中心（非健康实例数）。
     */
    public record RouteView(String id, String uri, int order, Long timeoutMillis, String timeoutSource,
                            String serviceId, Integer instanceCount, String instanceError) {
    }
}
