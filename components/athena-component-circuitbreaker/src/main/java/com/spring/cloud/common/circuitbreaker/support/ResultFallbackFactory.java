package com.spring.cloud.common.circuitbreaker.support;

import com.spring.cloud.common.dto.Result;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.openfeign.FallbackFactory;

/**
 * Feign 降级工厂基类：子类只决定「降级时返回什么」，异常归一与日志由基类处理。
 *
 * <pre>{@code
 * @Component
 * class StockFallbackFactory extends ResultFallbackFactory<StockClient> {
 *     @Override
 *     protected StockClient fallback(Throwable cause) {
 *         return request -> degrade(cause);
 *     }
 * }
 * }</pre>
 */
@Slf4j
public abstract class ResultFallbackFactory<T> implements FallbackFactory<T> {

    @Override
    public T create(Throwable cause) {
        log.warn("下游调用降级：{}", cause.toString());
        return fallback(cause);
    }

    /**
     * 子类返回降级实现，通常直接用 {@link #degrade(Throwable)} 组装响应。
     */
    protected abstract T fallback(Throwable cause);

    /**
     * 统一降级响应：熔断 503、超时 504、其它 503。
     */
    protected Result degrade(Throwable cause) {
        return FallbackResults.of(cause);
    }
}
