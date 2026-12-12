package com.spring.cloud.gateway.config;

import com.spring.cloud.gateway.filter.PerRouteConnectTimeoutRoutingFilter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.gateway.filter.NettyRoutingFilter;
import org.springframework.context.ApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 装配验证：真正起一个网关上下文，确认容器里只有一个 {@link NettyRoutingFilter}，而且是本项目的子类。
 *
 * <p>这一条不能只靠单测替代——子类没顶掉 SCG 自动配置时会出现两个 filter 都跑一遍，
 * 请求被代理两次，单测发现不了。这里也没有开
 * {@code spring.main.allow-bean-definition-overriding}：靠的是自动配置的
 * {@code @ConditionalOnMissingBean}，而不是同名覆盖。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.application.name=athena-gateway-connect-timeout-wiring",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false",
        "spring.cloud.sentinel.enabled=false",
        "spring.cloud.sentinel.filter.enabled=false",
        "athena.gateway.ratelimit.enabled=false"
})
@DisplayName("路由级连接超时装配")
class GatewayConnectTimeoutWiringTest {

    @Autowired
    private ApplicationContext context;

    @Test
    @DisplayName("容器里只有本项目的 NettyRoutingFilter，SCG 默认实现被顶掉")
    void replacesDefaultRoutingFilter() {
        assertThat(context.getBeansOfType(NettyRoutingFilter.class)).hasSize(1);
        assertThat(context.getBean(NettyRoutingFilter.class)).isInstanceOf(PerRouteConnectTimeoutRoutingFilter.class);
        // SCG 默认定义必须已被删除，否则它会在别处被重新实例化、请求被代理两次
        assertThat(context.containsBean("routingFilter")).isFalse();
    }
}
