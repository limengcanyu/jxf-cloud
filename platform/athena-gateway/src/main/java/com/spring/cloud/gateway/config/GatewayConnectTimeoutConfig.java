package com.spring.cloud.gateway.config;

import com.spring.cloud.gateway.filter.PerRouteConnectTimeoutRoutingFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.cloud.gateway.config.HttpClientProperties;
import org.springframework.cloud.gateway.filter.NettyRoutingFilter;
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.netty.http.client.HttpClient;

import java.util.List;

/**
 * 用支持路由级连接超时的实现替掉 SCG 默认的 {@link NettyRoutingFilter}。
 *
 * <p>SCG 那个 bean 没有 {@code @ConditionalOnMissingBean}，光声明同类型 bean 顶不掉它，
 * 所以这里同时注册 {@link ScgRoutingFilterDefinitionRemover} 把它的定义删掉再声明自己的。
 * 结果容器里只会有一个路由过滤器——这条由 {@code GatewayConnectTimeoutWiringTest} 守着。</p>
 */
@Configuration(proxyBeanMethods = false)
public class GatewayConnectTimeoutConfig {

    /**
     * 名字不能叫 {@code routingFilter}：网关开着 {@code allow-bean-definition-overriding}，
     * 同名时后注册的定义会覆盖前者，而自动配置一定在用户配置之后处理。
     */
    @Bean
    public NettyRoutingFilter perRouteConnectTimeoutRoutingFilter(HttpClient httpClient,
                                                                 ObjectProvider<List<HttpHeadersFilter>> headersFilters,
                                                                 HttpClientProperties properties) {
        return new PerRouteConnectTimeoutRoutingFilter(httpClient, headersFilters, properties);
    }

    /**
     * 删除 SCG 默认定义的 BFPP，必须 static：它要在配置类实例化之前就参与后处理。
     */
    @Bean
    public static BeanFactoryPostProcessor scgRoutingFilterDefinitionRemover() {
        return new ScgRoutingFilterDefinitionRemover();
    }
}
