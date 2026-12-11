package com.spring.cloud.gateway.health;

import com.spring.cloud.gateway.config.GatewayRouteHealthConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 网关路由表健康检查：只要路由表非空就 UP，为空或取路由失败则 DOWN。
 *
 * <p>正常路径和失败路径都覆盖：空表、取路由抛异常、超时、detail 截断、开关关闭不装配。</p>
 */
@DisplayName("网关路由表健康检查")
class GatewayRouteHealthIndicatorTest {

    private final ApplicationContextRunner contextRunner =
            new ApplicationContextRunner().withUserConfiguration(GatewayRouteHealthConfig.class);

    private static Route route(String id) {
        return Route.async()
                .id(id)
                .uri("lb://" + id)
                .asyncPredicate(exchange -> Mono.just(true))
                .build();
    }

    private static RouteLocator locatorOf(Route... routes) {
        return () -> Flux.fromArray(routes);
    }

    @SuppressWarnings("unchecked")
    private static List<String> routeIds(Health health) {
        return (List<String>) health.getDetails().get("routeIds");
    }

    private Health healthOf(RouteLocator locator) {
        return new GatewayRouteHealthIndicator(locator).health().block();
    }

    @Test
    @DisplayName("路由表非空 → UP，detail 带路由数与路由 ID")
    void upWhenRoutesPresent() {
        Health health = healthOf(locatorOf(route("order-service"), route("user-service")));

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails()).containsEntry("routeCount", 2);
        assertThat(routeIds(health)).containsExactly("order-service", "user-service");
    }

    @Test
    @DisplayName("路由表为空 → DOWN，并给出排查方向")
    void downWhenNoRoutes() {
        Health health = healthOf(locatorOf());

        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails()).containsEntry("routeCount", 0);
        assertThat(health.getDetails().get("reason").toString()).contains("spring.cloud.gateway.server.webflux.routes");
    }

    @Test
    @DisplayName("取路由抛异常 → DOWN，带异常类型")
    void downWhenLocatorFails() {
        Health health = healthOf(() -> Flux.error(new IllegalStateException("route source unavailable")));

        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails().get("error").toString())
                .contains("IllegalStateException")
                .contains("route source unavailable");
    }

    @Test
    @DisplayName("取路由挂住 → 超时后 DOWN，不会把探针拖死")
    void downWhenLocatorHangs() {
        RouteLocator hanging = () -> Flux.never();
        Health health = new GatewayRouteHealthIndicator(hanging, Duration.ofMillis(50)).health().block();

        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails().get("error").toString()).contains("TimeoutException");
    }

    @Test
    @DisplayName("路由很多时 detail 只列前 10 个，routeCount 仍是全量")
    void truncatesRouteIdsInDetail() {
        Route[] routes = IntStream.rangeClosed(1, 15)
                .mapToObj(index -> route("service-" + index))
                .toArray(Route[]::new);

        Health health = healthOf(locatorOf(routes));

        assertThat(health.getDetails()).containsEntry("routeCount", 15);
        assertThat(routeIds(health)).hasSize(10);
    }

    @Test
    @DisplayName("默认装配：开关缺省时注册健康检查")
    void beanRegisteredByDefault() {
        contextRunner.withBean(RouteLocator.class, GatewayRouteHealthIndicatorTest::noRoute)
                .run(context -> assertThat(context).hasSingleBean(GatewayRouteHealthIndicator.class));
    }

    @Test
    @DisplayName("开关关闭时不注册健康检查")
    void beanAbsentWhenDisabled() {
        contextRunner.withPropertyValues("athena.gateway.health.routes.enabled=false")
                .withBean(RouteLocator.class, GatewayRouteHealthIndicatorTest::noRoute)
                .run(context -> assertThat(context).doesNotHaveBean(GatewayRouteHealthIndicator.class));
    }

    private static RouteLocator noRoute() {
        return Flux::empty;
    }
}
