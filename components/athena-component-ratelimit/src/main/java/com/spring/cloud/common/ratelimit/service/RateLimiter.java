package com.spring.cloud.common.ratelimit.service;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.common.ratelimit.config.AthenaRateLimitProperties;
import com.spring.cloud.common.ratelimit.store.RateLimitStore;
import com.spring.cloud.common.ratelimit.support.RateLimitKeyResolver;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;

/**
 * 限流入口：注解切面与编程式调用共用同一套取令牌逻辑。
 * <p>
 * {@code scope} 用来隔离额度（注解方式是「类名#方法名」），{@code key} 是业务维度值（用户 ID、手机号等）。
 */
@Slf4j
public class RateLimiter {

    private final RateLimitStore rateLimitStore;

    private final RateLimitKeyResolver keyResolver;

    private final AthenaRateLimitProperties properties;

    public RateLimiter(RateLimitStore rateLimitStore, RateLimitKeyResolver keyResolver, AthenaRateLimitProperties properties) {
        this.rateLimitStore = rateLimitStore;
        this.keyResolver = keyResolver;
        this.properties = properties;
    }

    /**
     * 尝试取一个令牌；超出额度返回 false，Redis 异常按 fail-open / fail-closed 处理。
     */
    public boolean tryAcquire(String scope, String key, int permitsPerSecond, int burstCapacity) {
        int permits = permitsPerSecond > 0 ? permitsPerSecond : properties.getDefaultPermits();
        int burst = resolveBurst(permits, burstCapacity);
        String bucketKey = properties.getKeyPrefix() + ':' + scope + ':' + keyResolver.digest(key);
        try {
            return rateLimitStore.tryAcquire(bucketKey, permits, burst, 1);
        } catch (RuntimeException exception) {
            if (properties.isFailOpen()) {
                log.warn("限流存储不可用，按 fail-open 放行：scope={}", scope, exception);
                return true;
            }
            log.error("限流存储不可用，按 fail-closed 拒绝：scope={}", scope, exception);
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "503", "限流校验暂不可用，请稍后重试");
        }
    }

    private int resolveBurst(int permits, int burstCapacity) {
        if (burstCapacity > 0) {
            return burstCapacity;
        }
        return properties.getDefaultBurst() > 0 ? properties.getDefaultBurst() : permits;
    }
}
