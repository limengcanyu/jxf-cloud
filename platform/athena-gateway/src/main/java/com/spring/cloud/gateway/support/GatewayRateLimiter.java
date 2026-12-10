package com.spring.cloud.gateway.support;

import reactor.core.publisher.Mono;

/**
 * 网关限流 SPI：只有「这个 key 现在还能不能过」一个语义，方便替换实现与控制测试成本。
 */
@FunctionalInterface
public interface GatewayRateLimiter {

    /**
     * 尝试获取令牌，true 表示放行。
     */
    Mono<Boolean> tryAcquire(String key);
}
