package com.spring.cloud.common.circuitbreaker.support;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 互斥守卫：用伪造 ClassLoader 模拟「对方实现也在 classpath 上」，不需要真的引入依赖。
 */
class CircuitBreakerConflictGuardTest {

    private static final String SENTINEL_MARKER = "com.alibaba.csp.sentinel.SphU";

    @Test
    @DisplayName("只有 resilience4j 时校验通过")
    void passesWhenOnlyResilience4jPresent() {
        assertThatCode(() -> CircuitBreakerConflictGuard.verify(getClass().getClassLoader()))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("检测到 Sentinel 时抛出可读异常")
    void failsWhenSentinelPresent() {
        assertThatThrownBy(() -> CircuitBreakerConflictGuard.verifyPresence(SENTINEL_MARKER::equals))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("同一服务只能引入一个熔断实现")
                .hasMessageContaining("athena-component-circuitbreaker");
    }
}
