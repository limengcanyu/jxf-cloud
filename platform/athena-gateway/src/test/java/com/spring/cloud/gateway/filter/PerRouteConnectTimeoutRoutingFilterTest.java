package com.spring.cloud.gateway.filter;

import io.netty.channel.ChannelOption;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cloud.gateway.config.HttpClientProperties;
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter;
import org.springframework.core.ResolvableType;
import reactor.netty.http.client.HttpClient;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 这个组件最要紧的性质不是「超时生效了」，而是<b>换客户端没有副作用</b>：
 * 不能改到共享实例（否则一条路由的设置污染全部），也不能另起连接池（否则每加一条路由多一个池）。
 */
@DisplayName("路由级连接超时 filter")
class PerRouteConnectTimeoutRoutingFilterTest {

    private static final ChannelOption<Integer> CONNECT = ChannelOption.CONNECT_TIMEOUT_MILLIS;

    private HttpClientProperties properties;

    private HttpClient shared;

    private PerRouteConnectTimeoutRoutingFilter filter;

    @BeforeEach
    void setUp() {
        properties = new HttpClientProperties();
        properties.setConnectTimeout(3000);
        // 全局值已经由 HttpClientFactory 应用在注入的 client 上，这里模拟同样的状态
        shared = HttpClient.create().option(CONNECT, 3000);
        filter = new PerRouteConnectTimeoutRoutingFilter(shared, headersFilters(), properties);
    }

    @Test
    @DisplayName("metadata 覆盖：返回的是复制体，超时改成路由值")
    void metadataOverridesConnectTimeout() {
        HttpClient client = filter.clientFor(shared, 1000);

        assertThat(client).isNotSameAs(shared);
        assertThat(connectTimeoutOf(client)).isEqualTo(1000);
    }

    @Test
    @DisplayName("共享实例的配置不能被改：其余路由仍走全局 3s")
    void sharedClientIsNotMutated() {
        filter.clientFor(shared, 1000);
        filter.clientFor(shared, 2000);

        assertThat(connectTimeoutOf(shared)).isEqualTo(3000);
    }

    @Test
    @DisplayName("同一个超时值复用同一个客户端，不会每请求复制一份")
    void sameMillisReusesClient() {
        HttpClient first = filter.clientFor(shared, 1000);
        HttpClient second = filter.clientFor(shared, 1000);

        assertThat(second).isSameAs(first);
    }

    @Test
    @DisplayName("不同超时值给出不同客户端")
    void differentMillisDifferentClient() {
        assertThat(filter.clientFor(shared, 1000)).isNotSameAs(filter.clientFor(shared, 2000));
    }

    @Test
    @DisplayName("复制体与原实例共用一个连接池")
    void sharesConnectionProvider() {
        HttpClient client = filter.clientFor(shared, 1000);

        assertThat(client.configuration().connectionProvider())
                .isSameAs(shared.configuration().connectionProvider());
    }

    @Test
    @DisplayName("0 表示明确不设连接超时")
    void zeroDisablesConnectTimeout() {
        assertThat(connectTimeoutOf(filter.clientFor(shared, 0))).isZero();
    }

    @SuppressWarnings("unchecked")
    private static Integer connectTimeoutOf(HttpClient client) {
        return (Integer) client.configuration().options().get(CONNECT);
    }

    private static ObjectProvider<List<HttpHeadersFilter>> headersFilters() {
        return new DefaultListableBeanFactory()
                .getBeanProvider(ResolvableType.forClassWithGenerics(List.class, HttpHeadersFilter.class));
    }
}
