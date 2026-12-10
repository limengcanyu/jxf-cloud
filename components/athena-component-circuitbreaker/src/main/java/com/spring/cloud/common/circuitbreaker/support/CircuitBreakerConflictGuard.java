package com.spring.cloud.common.circuitbreaker.support;

import org.springframework.util.ClassUtils;

import java.util.function.Predicate;

/**
 * 互斥守卫：同一服务只能引入一个熔断实现。
 * <p>
 * 两个实现都会去接管 Feign 的调用链，同时存在时谁生效取决于自动配置顺序，
 * 表现为随机降级、随机错误码，线上极难定位。这里直接把问题提前到启动期。
 */
public final class CircuitBreakerConflictGuard {

    private static final String[] SENTINEL_MARKER_CLASSES = {
            "com.alibaba.csp.sentinel.SphU"
    };

    private static final String MESSAGE = "同一服务只能引入一个熔断实现，检测到 Sentinel 与 resilience4j 同时存在，"
            + "请移除 athena-component-circuitbreaker 或 athena-component-circuitbreaker-sentinel 其中之一";

    private CircuitBreakerConflictGuard() {
    }

    /**
     * 以 Bean 形式注册时需要可实例化；构造本身不带副作用，校验在 {@link #verify(ClassLoader)} 里。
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
        for (String markerClass : SENTINEL_MARKER_CLASSES) {
            if (presence.test(markerClass)) {
                throw new IllegalStateException(MESSAGE);
            }
        }
    }

    public static String conflictMessage() {
        return MESSAGE;
    }
}
