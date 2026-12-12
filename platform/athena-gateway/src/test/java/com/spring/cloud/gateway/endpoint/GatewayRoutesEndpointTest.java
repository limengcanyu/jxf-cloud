package com.spring.cloud.gateway.endpoint;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.client.DefaultServiceInstance;
import org.springframework.cloud.client.discovery.ReactiveDiscoveryClient;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.gateway.config.HttpClientProperties;
import com.spring.cloud.gateway.config.GatewayRoutesEndpointConfig;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import reactor.core.publisher.Flux;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link GatewayRoutesEndpoint} 的解析规则：超时来源（metadata / global / none）必须与转发时一致，
 * 实例数查询失败不能把端点变成 500。
 */
@DisplayName("网关路由诊断端点")
class GatewayRoutesEndpointTest {

    private static final String SERVICE = "spring-cloud-order-service";

    private static Route route(String id, String uri, Object responseTimeout) {
        return route(id, uri, responseTimeout, null);
    }

    private static Route route(String id, String uri, Object responseTimeout, Object connectTimeout) {
        // Route.Builder.build() 要求有 predicate，这里给一个永远匹配的
        Route.AsyncBuilder builder = Route.async().id(id).uri(URI.create(uri)).predicate(exchange -> true);
        if (responseTimeout != null) {
            builder.metadata("response-timeout", responseTimeout);
        }
        if (connectTimeout != null) {
            builder.metadata("connect-timeout", connectTimeout);
        }
        return builder.build();
    }

    private static RouteLocator locator(Route... routes) {
        return () -> Flux.fromArray(routes);
    }

    private static GatewayRoutesEndpoint endpoint(List<Route> routes, ReactiveDiscoveryClient client, long globalMs) {
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        if (client != null) {
            factory.registerBeanDefinition("discoveryClient", new RootBeanDefinition(ReactiveDiscoveryClient.class,
                    () -> client));
        }
        HttpClientProperties properties = new HttpClientProperties();
        properties.setResponseTimeout(Duration.ofMillis(globalMs));
        properties.setConnectTimeout((int) globalMs / 4);
        return new GatewayRoutesEndpoint(locator(routes.toArray(new Route[0])),
                factory.getBeanProvider(ReactiveDiscoveryClient.class), properties);
    }

    private static ReactiveDiscoveryClient discovery(List<ServiceInstance> instances) {
        return new ReactiveDiscoveryClient() {
            @Override
            public String description() {
                return "fake";
            }

            @Override
            public Flux<ServiceInstance> getInstances(String serviceId) {
                return Flux.fromIterable(instances);
            }

            @Override
            public Flux<String> getServices() {
                return Flux.just(SERVICE);
            }
        };
    }

    @Test
    @DisplayName("metadata 有值就用它，并标出来源")
    void usesMetadataTimeout() {
        GatewayRoutesEndpoint.RoutesView view = endpoint(
                List.of(route("order-service", "lb://" + SERVICE, 300)), discovery(List.of()), 10000).routes().block();

        assertThat(view).isNotNull();
        assertThat(view.globalTimeoutMillis()).isEqualTo(10000L);
        assertThat(view.routes()).singleElement().satisfies(route -> {
            assertThat(route.timeoutMillis()).isEqualTo(300L);
            assertThat(route.timeoutSource()).isEqualTo("metadata");
        });
    }

    @Test
    @DisplayName("没有 metadata 时回退全局值")
    void fallsBackToGlobalTimeout() {
        GatewayRoutesEndpoint.RoutesView view = endpoint(
                List.of(route("legacy-report", "http://report.internal:8080", null)), null, 10000).routes().block();

        assertThat(view).isNotNull();
        assertThat(view.routes()).singleElement().satisfies(route -> {
            assertThat(route.timeoutMillis()).isEqualTo(10000L);
            assertThat(route.timeoutSource()).isEqualTo("global");
            assertThat(route.serviceId()).isNull();
            assertThat(route.instanceCount()).isNull();
        });
    }

    @Test
    @DisplayName("metadata 为负数等于不设超时，不回退全局")
    void negativeMetadataMeansNoTimeout() {
        GatewayRoutesEndpoint.RoutesView view = endpoint(
                List.of(route("long-poll", "lb://" + SERVICE, -1)), discovery(List.of()), 10000).routes().block();

        assertThat(view).isNotNull();
        assertThat(view.routes()).singleElement().satisfies(route -> {
            assertThat(route.timeoutMillis()).isNull();
            assertThat(route.timeoutSource()).isEqualTo("none");
        });
    }

    @Test
    @DisplayName("数字字符串形式的超时同样生效")
    void acceptsStringTimeout() {
        GatewayRoutesEndpoint.RoutesView view = endpoint(
                List.of(route("stock-service", "lb://" + SERVICE, "3000")), discovery(List.of()), 10000).routes()
                .block();

        assertThat(view).isNotNull();
        assertThat(view.routes()).singleElement()
                .satisfies(route -> assertThat(route.timeoutMillis()).isEqualTo(3000L));
    }

    @Test
    @DisplayName("lb 路由报实例数")
    void reportsInstanceCount() {
        List<ServiceInstance> instances = List.of(
                new DefaultServiceInstance("a", SERVICE, "10.0.0.1", 8011, false),
                new DefaultServiceInstance("b", SERVICE, "10.0.0.2", 8011, false));

        GatewayRoutesEndpoint.RoutesView view = endpoint(
                List.of(route("order-service", "lb://" + SERVICE, 10000)), discovery(instances), 10000).routes()
                .block();

        assertThat(view).isNotNull();
        assertThat(view.routes()).singleElement().satisfies(route -> {
            assertThat(route.serviceId()).isEqualTo(SERVICE);
            assertThat(route.instanceCount()).isEqualTo(2);
            assertThat(route.instanceError()).isNull();
        });
    }

    @Test
    @DisplayName("注册中心查询失败只降级成字段，不抛出")
    void degradesWhenDiscoveryFails() {
        ReactiveDiscoveryClient failing = new ReactiveDiscoveryClient() {
            @Override
            public String description() {
                return "failing";
            }

            @Override
            public Flux<ServiceInstance> getInstances(String serviceId) {
                return Flux.error(new IllegalStateException("eureka down"));
            }

            @Override
            public Flux<String> getServices() {
                return Flux.empty();
            }
        };

        GatewayRoutesEndpoint.RoutesView view = endpoint(
                List.of(route("order-service", "lb://" + SERVICE, 10000)), failing, 10000).routes().block();

        assertThat(view).isNotNull();
        assertThat(view.routes()).singleElement().satisfies(route -> {
            assertThat(route.instanceCount()).isNull();
            assertThat(route.instanceError()).contains("eureka down");
            assertThat(route.timeoutMillis()).isEqualTo(10000L);
        });
    }

    @Test
    @DisplayName("没有注册中心客户端时仍能出超时信息")
    void worksWithoutDiscoveryClient() {
        GatewayRoutesEndpoint.RoutesView view = endpoint(
                List.of(route("order-service", "lb://" + SERVICE, 3000)), null, 10000).routes().block();

        assertThat(view).isNotNull();
        assertThat(view.routes()).singleElement().satisfies(route -> {
            assertThat(route.timeoutMillis()).isEqualTo(3000L);
            assertThat(route.instanceCount()).isNull();
            assertThat(route.instanceError()).contains("ReactiveDiscoveryClient");
        });
    }

    @Test
    @DisplayName("多条路由按路由表顺序输出")
    void keepsOrder() {
        List<Route> routes = new ArrayList<>();
        routes.add(route("order-service", "lb://" + SERVICE, 10000));
        routes.add(route("stock-service", "lb://spring-cloud-stock-service", 3000));

        GatewayRoutesEndpoint.RoutesView view = endpoint(routes, discovery(List.of()), 10000).routes().block();

        assertThat(view).isNotNull();
        assertThat(view.routes()).extracting(GatewayRoutesEndpoint.RouteView::id)
                .containsExactly("order-service", "stock-service");
    }

    @Test
    @DisplayName("连接超时：metadata 有值就用它，来源标 metadata")
    void connectTimeoutFromMetadata() {
        GatewayRoutesEndpoint.RoutesView view = endpoint(
                List.of(route("stock-service", "lb://" + SERVICE, 3000, 1000)), discovery(List.of()), 10000)
                .routes().block();

        assertThat(view).isNotNull();
        assertThat(view.globalConnectTimeoutMillis()).isEqualTo(2500);
        assertThat(view.routes()).singleElement().satisfies(route -> {
            assertThat(route.connectTimeoutMillis()).isEqualTo(1000);
            assertThat(route.connectTimeoutSource()).isEqualTo("metadata");
        });
    }

    @Test
    @DisplayName("连接超时：没写 metadata 时回退全局值")
    void connectTimeoutFallsBackToGlobal() {
        GatewayRoutesEndpoint.RoutesView view = endpoint(
                List.of(route("legacy-report", "http://report.internal:8080", null)), null, 10000).routes().block();

        assertThat(view).isNotNull();
        assertThat(view.routes()).singleElement().satisfies(route ->
                assertThat(route.connectTimeoutSource()).isEqualTo("global"));
    }

    @Test
    @DisplayName("连接超时：负数与非法值等于不设超时（0），不回退全局")
    void connectTimeoutNegativeOrGarbageMeansDisabled() {
        GatewayRoutesEndpoint.RoutesView view = endpoint(
                List.of(route("long-poll", "lb://" + SERVICE, null, -1),
                        route("typo", "lb://" + SERVICE, null, "1s")),
                discovery(List.of()), 10000).routes().block();

        assertThat(view).isNotNull();
        assertThat(view.routes()).hasSize(2).allSatisfy(route -> {
            assertThat(route.connectTimeoutMillis()).isZero();
            assertThat(route.connectTimeoutSource()).isEqualTo("metadata");
        });
    }

    @Test
    @DisplayName("连接超时与响应超时互不影响：只配一个时另一个照常回退")
    void connectAndResponseTimeoutAreIndependent() {
        GatewayRoutesEndpoint.RoutesView view = endpoint(
                List.of(route("only-connect", "lb://" + SERVICE, null, 800)), discovery(List.of()), 10000)
                .routes().block();

        assertThat(view).isNotNull();
        assertThat(view.routes()).singleElement().satisfies(route -> {
            assertThat(route.connectTimeoutMillis()).isEqualTo(800);
            assertThat(route.timeoutSource()).isEqualTo("global");
        });
    }

    @Test
    @DisplayName("athena.gateway.routes-endpoint.enabled=false 时不装配")
    void notRegisteredWhenDisabled() {
        new ApplicationContextRunner()
                .withUserConfiguration(GatewayRoutesEndpointConfig.class)
                .withBean(RouteLocator.class, () -> locator())
                .withBean(HttpClientProperties.class, HttpClientProperties::new)
                .withPropertyValues("athena.gateway.routes-endpoint.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(GatewayRoutesEndpoint.class));
    }

    @Test
    @DisplayName("默认装配端点")
    void registeredByDefault() {
        new ApplicationContextRunner()
                .withUserConfiguration(GatewayRoutesEndpointConfig.class)
                .withBean(RouteLocator.class, () -> locator())
                .withBean(HttpClientProperties.class, HttpClientProperties::new)
                .run(context -> assertThat(context).hasSingleBean(GatewayRoutesEndpoint.class));
    }
}
