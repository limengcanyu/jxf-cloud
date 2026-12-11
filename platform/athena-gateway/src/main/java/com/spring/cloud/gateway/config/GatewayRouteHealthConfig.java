package com.spring.cloud.gateway.config;

import com.spring.cloud.gateway.health.GatewayRouteHealthIndicator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 网关路由表健康检查装配，默认开启，可用 {@code athena.gateway.health.routes.enabled=false} 关闭。
 *
 * <p>健康贡献者名为 {@code gatewayRoutes}，由 readiness 分组按名字引入。</p>
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "athena.gateway.health.routes", name = "enabled", havingValue = "true",
        matchIfMissing = true)
public class GatewayRouteHealthConfig {

    /**
     * 注入的是网关的 {@code cachedCompositeRouteLocator}（@Primary），即实际生效的路由表。
     */
    @Bean
    @ConditionalOnMissingBean
    public GatewayRouteHealthIndicator gatewayRoutesHealthIndicator(RouteLocator routeLocator) {
        return new GatewayRouteHealthIndicator(routeLocator);
    }
}
