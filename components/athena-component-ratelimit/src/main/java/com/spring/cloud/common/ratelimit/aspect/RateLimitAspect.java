package com.spring.cloud.common.ratelimit.aspect;

import com.spring.cloud.common.ratelimit.annotation.RateLimit;
import com.spring.cloud.common.ratelimit.exception.RateLimitException;
import com.spring.cloud.common.ratelimit.service.RateLimiter;
import com.spring.cloud.common.ratelimit.support.RateLimitKeyResolver;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.util.StringUtils;

import java.lang.reflect.Method;

/**
 * 限流切面：比幂等切面更外层，先判断「这一秒还有没有额度」，再判断「是不是重复请求」。
 */
@Aspect
@Order(Ordered.HIGHEST_PRECEDENCE + 50)
public class RateLimitAspect {

    private static final String DEFAULT_MESSAGE = "请求过于频繁，请稍后再试";

    private final RateLimiter rateLimiter;

    private final RateLimitKeyResolver keyResolver;

    public RateLimitAspect(RateLimiter rateLimiter, RateLimitKeyResolver keyResolver) {
        this.rateLimiter = rateLimiter;
        this.keyResolver = keyResolver;
    }

    @Around("@annotation(rateLimit)")
    public Object around(ProceedingJoinPoint joinPoint, RateLimit rateLimit) throws Throwable {
        Method method = ((MethodSignature) joinPoint.getSignature()).getMethod();
        String scope = method.getDeclaringClass().getName() + '#' + method.getName();
        String key = keyResolver.resolve(rateLimit.key(), method, joinPoint.getArgs(), joinPoint.getTarget());
        if (!rateLimiter.tryAcquire(scope, key, rateLimit.permits(), rateLimit.burst())) {
            throw new RateLimitException(message(rateLimit));
        }
        return joinPoint.proceed();
    }

    private String message(RateLimit rateLimit) {
        return StringUtils.hasText(rateLimit.message()) ? rateLimit.message() : DEFAULT_MESSAGE;
    }
}
