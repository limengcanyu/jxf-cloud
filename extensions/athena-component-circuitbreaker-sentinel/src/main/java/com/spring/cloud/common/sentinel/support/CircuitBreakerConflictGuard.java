package com.spring.cloud.common.sentinel.support;

import org.springframework.util.ClassUtils;

import java.util.function.Predicate;

/**
 * 互斥守卫：同一服务只能引入一个熔断实现，检测到 resilience4j 就拒绝启动。
 */
public final class CircuitBreakerConflictGuard {

    private static final String[] RESILIENCE4J_MARKER_CLASSES = {
            "io.github.resilience4j.circuitbreaker.CircuitBreaker"
    };

    private static final String MESSAGE = "同一服务只能引入一个熔断实现，检测到 resilience4j 与 Sentinel 同时存在，"
            + "请移除 athena-component-circuitbreaker 或 athena-component-circuitbreaker-sentinel 其中之一";

    private CircuitBreakerConflictGuard() {
    }

    /**
     * 以 Bean 形式注册时需要可实例化；构造本身不带副作用。
     */
    public static CircuitBreakerConflictGuard instance() {
        return new CircuitBreakerConflictGuard();
    }

    public static void verify(ClassLoader classLoader) {
        verifyPresence(markerClass -> ClassUtils.isPresent(markerClass, classLoader));
    }

    /**
     * 存在性判定单独抽出来，测试里可以直接模拟「对方实现也在 classpath 上」。
     */
    static void verifyPresence(Predicate<String> presence) {
        for (String markerClass : RESILIENCE4J_MARKER_CLASSES) {
            if (presence.test(markerClass)) {
                throw new IllegalStateException(MESSAGE);
            }
        }
    }

    public static String conflictMessage() {
        return MESSAGE;
    }
}
