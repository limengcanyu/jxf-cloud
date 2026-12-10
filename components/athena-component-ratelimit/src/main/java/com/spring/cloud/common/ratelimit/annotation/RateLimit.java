package com.spring.cloud.common.ratelimit.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 接口限流：令牌桶算法，多实例共享同一份额度。
 * <p>
 * {@code key} 支持 SpEL，例如 {@code "#userId"}、{@code "#request.phone"}；留空表示按接口全局限流。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface RateLimit {

    /**
     * 每秒补充的令牌数（稳态 QPS）；小于等于 0 时取配置 {@code athena.ratelimit.default-permits}。
     */
    int permits() default -1;

    /**
     * 桶容量（允许的瞬时突发）；小于等于 0 时等于 {@link #permits()}。
     */
    int burst() default -1;

    /**
     * 限流维度表达式，SpEL；为空表示整个接口共用一个桶。
     */
    String key() default "";

    /**
     * 拒绝时的提示文案，为空取默认文案。
     */
    String message() default "";
}
