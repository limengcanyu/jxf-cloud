package com.spring.cloud.common.sentinel.support;

import com.spring.cloud.common.dto.Result;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.openfeign.FallbackFactory;

/**
 * Sentinel 版 Feign 降级工厂基类，与 resilience4j 版同形，业务切换实现时只改 pom。
 */
@Slf4j
public abstract class SentinelResultFallbackFactory<T> implements FallbackFactory<T> {

    @Override
    public T create(Throwable cause) {
        log.warn("下游调用降级（Sentinel）：{}", cause.toString());
        return fallback(cause);
    }

    protected abstract T fallback(Throwable cause);

    protected Result degrade(Throwable cause) {
        return SentinelFallbackResults.of(cause);
    }
}
