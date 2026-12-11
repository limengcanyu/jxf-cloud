package com.spring.cloud.gateway.health;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.ReactiveHealthIndicator;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;

/**
 * 网关路由表健康检查：路由数大于 0 才算 UP。
 *
 * <p>只判断网关自身状态，不去探测下游实例：网关是唯一入口，任何一个业务服务挂掉就摘掉入口，
 * 比「某个服务暂时不可用」严重得多。下游可用性交给各自服务的 readiness 与负载均衡重试。</p>
 *
 * <p>在 readiness 分组里生效，liveness 只看 {@code livenessState}——路由表重建不该触发重启。</p>
 */
public class GatewayRouteHealthIndicator implements ReactiveHealthIndicator {

    /**
     * detail 里最多列出的路由 ID 数量，避免健康输出过长。
     */
    private static final int MAX_ROUTE_IDS = 10;

    private final RouteLocator routeLocator;

    private final Duration timeout;

    public GatewayRouteHealthIndicator(RouteLocator routeLocator) {
        this(routeLocator, Duration.ofSeconds(2));
    }

    public GatewayRouteHealthIndicator(RouteLocator routeLocator, Duration timeout) {
        this.routeLocator = routeLocator;
        this.timeout = timeout;
    }

    @Override
    public Mono<Health> health() {
        return routeLocator.getRoutes()
                .map(Route::getId)
                .collectList()
                .timeout(timeout)
                .map(this::toHealth)
                .onErrorResume(this::toDown);
    }

    private Health toHealth(List<String> routeIds) {
        if (routeIds.isEmpty()) {
            return Health.down()
                    .withDetail("routeCount", 0)
                    .withDetail("reason",
                            "路由表为空：检查 spring.cloud.gateway.server.webflux.routes 与 discovery locator 配置")
                    .build();
        }
        return Health.up()
                .withDetail("routeCount", routeIds.size())
                .withDetail("routeIds", routeIds.stream().limit(MAX_ROUTE_IDS).toList())
                .build();
    }

    private Mono<Health> toDown(Throwable error) {
        String message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        return Mono.just(Health.down()
                .withDetail("routeCount", -1)
                .withDetail("error", error.getClass().getSimpleName() + ": " + message)
                .build());
    }
}
