package com.spring.cloud.common.idempotent.annotation;

import com.spring.cloud.common.idempotent.enums.IdempotentType;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 接口幂等：标注在 Controller 方法上，由 {@code IdempotentAspect} 在事务开启前拦截。
 * <p>
 * {@code key} 支持 SpEL，可直接引用参数名（需编译期 {@code -parameters}），例如
 * {@code "#request.userId + ':' + #request.skuId"}；留空时对全部入参做摘要。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface Idempotent {

    /**
     * 幂等模式，默认按参数去重。
     */
    IdempotentType type() default IdempotentType.PARAM;

    /**
     * 幂等键表达式，SpEL。为空表示使用全部入参。
     */
    String key() default "";

    /**
     * 去重窗口，单位秒；小于等于 0 时取配置 {@code athena.idempotent.default-ttl}。
     */
    long ttlSeconds() default -1;

    /**
     * 拒绝时的提示文案，为空取默认文案。
     */
    String message() default "";
}
