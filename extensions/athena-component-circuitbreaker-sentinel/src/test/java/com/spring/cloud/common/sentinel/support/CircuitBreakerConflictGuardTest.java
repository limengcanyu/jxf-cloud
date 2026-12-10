package com.spring.cloud.common.sentinel.support;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 互斥守卫：Sentinel 侧检测 resilience4j，防止两个熔断实现同时接管 Feign。
 */
class CircuitBreakerConflictGuardTest {

    private static final String RESILIENCE4J_MARKER = "io.github.resilience4j.circuitbreaker.CircuitBreaker";

    @Test
    @DisplayName("只有 Sentinel 时校验通过")
    void passesWhenOnlySentinelPresent() {
        assertThatCode(() -> CircuitBreakerConflictGuard.verify(getClass().getClassLoader()))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("检测到 resilience4j 时抛出可读异常")
    void failsWhenResilience4jPresent() {
        assertThatThrownBy(() -> CircuitBreakerConflictGuard.verifyPresence(RESILIENCE4J_MARKER::equals))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("同一服务只能引入一个熔断实现")
                .hasMessageContaining("athena-component-circuitbreaker-sentinel");
    }
}
