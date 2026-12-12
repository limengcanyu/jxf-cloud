package com.spring.cloud.gateway.support;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.route.Route;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 解析规则要和响应超时同一套，否则运维看两条超时会得到互相矛盾的解释。
 */
@DisplayName("路由级连接超时解析")
class RouteConnectTimeoutTest {

    private static Route route(Object connectTimeout) {
        Route.AsyncBuilder builder = Route.async().id("r").uri(URI.create("lb://svc")).predicate(exchange -> true);
        if (connectTimeout != null) {
            builder.metadata(RouteConnectTimeout.METADATA_KEY, connectTimeout);
        }
        return builder.build();
    }

    @Test
    @DisplayName("metadata 有合法值就用它")
    void usesMetadata() {
        RouteConnectTimeout.Resolved resolved = RouteConnectTimeout.resolve(route(1200), 3000);

        assertThat(resolved.millis()).isEqualTo(1200);
        assertThat(resolved.source()).isEqualTo(RouteConnectTimeout.SOURCE_METADATA);
        assertThat(resolved.overridesGlobal()).isTrue();
    }

    @Test
    @DisplayName("字符串数字也认（YAML 里可能被引号包住）")
    void acceptsStringNumber() {
        RouteConnectTimeout.Resolved resolved = RouteConnectTimeout.resolve(route("1500"), 3000);

        assertThat(resolved.millis()).isEqualTo(1500);
    }

    @Test
    @DisplayName("没有 metadata 时回退全局值，且不需要自己换客户端")
    void fallsBackToGlobal() {
        RouteConnectTimeout.Resolved resolved = RouteConnectTimeout.resolve(route(null), 3000);

        assertThat(resolved.millis()).isEqualTo(3000);
        assertThat(resolved.source()).isEqualTo(RouteConnectTimeout.SOURCE_GLOBAL);
        assertThat(resolved.overridesGlobal()).isFalse();
    }

    @Test
    @DisplayName("两处都没配：交给 Reactor Netty 默认值")
    void noneConfigured() {
        RouteConnectTimeout.Resolved resolved = RouteConnectTimeout.resolve(route(null), null);

        assertThat(resolved.millis()).isNull();
        assertThat(resolved.source()).isEqualTo(RouteConnectTimeout.SOURCE_NONE);
        assertThat(resolved.overridesGlobal()).isFalse();
    }

    @Test
    @DisplayName("负数 = 明确不设超时，不回退全局")
    void negativeMeansDisabled() {
        RouteConnectTimeout.Resolved resolved = RouteConnectTimeout.resolve(route(-1), 3000);

        assertThat(resolved.millis()).isZero();
        assertThat(resolved.source()).isEqualTo(RouteConnectTimeout.SOURCE_METADATA);
    }

    @Test
    @DisplayName("非法值同样按「不设超时」处理，不静默退回全局")
    void garbageMeansDisabled() {
        RouteConnectTimeout.Resolved resolved = RouteConnectTimeout.resolve(route("1s"), 3000);

        assertThat(resolved.millis()).isZero();
        assertThat(resolved.source()).isEqualTo(RouteConnectTimeout.SOURCE_METADATA);
    }

    @Test
    @DisplayName("0 是合法值：禁用连接超时，也标 metadata")
    void zeroIsExplicit() {
        RouteConnectTimeout.Resolved resolved = RouteConnectTimeout.resolve(route(0), 3000);

        assertThat(resolved.millis()).isZero();
        assertThat(resolved.source()).isEqualTo(RouteConnectTimeout.SOURCE_METADATA);
        assertThat(resolved.overridesGlobal()).isTrue();
    }
}
