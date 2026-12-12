package com.spring.cloud.gateway.config;

import com.spring.cloud.gateway.endpoint.GatewayRoutesEndpoint;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cloud.client.discovery.ReactiveDiscoveryClient;
import org.springframework.cloud.gateway.config.HttpClientProperties;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 路由诊断端点装配，默认开启，可用 {@code athena.gateway.routes-endpoint.enabled=false} 关闭。
 *
 * <p>只装配 bean，不碰 {@code management.endpoints.web.exposure.include}：端点要对外可见，
 * 由运维在自己的配置里显式加 {@code gateway-routes}——默认暴露等于把内网拓扑开在网关入口上。</p>
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "athena.gateway.routes-endpoint", name = "enabled", havingValue = "true",
        matchIfMissing = true)
public class GatewayRoutesEndpointConfig {

    /**
     * 注入的 {@code RouteLocator} 是网关的 {@code cachedCompositeRouteLocator}，即实际生效的路由表；
     * {@code ReactiveDiscoveryClient} 可能不存在（网关单机压测时不接注册中心），用 {@code ObjectProvider} 容忍。
     */
    @Bean
    @ConditionalOnMissingBean
    public GatewayRoutesEndpoint gatewayRoutesEndpoint(RouteLocator routeLocator,
                                                       ObjectProvider<ReactiveDiscoveryClient> discoveryClient,
                                                       HttpClientProperties httpClientProperties) {
        return new GatewayRoutesEndpoint(routeLocator, discoveryClient, httpClientProperties);
    }
}
